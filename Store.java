import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** DB_PESSIMISTIC = SELECT ... FOR UPDATE (row lock), DB_OPTIMISTIC = version check, DB_NO_LOCK = deliberately unsafe (benchmark only). */
enum DbStrategy { DB_PESSIMISTIC, DB_OPTIMISTIC, DB_NO_LOCK }

/** All database logic: users, shows, seats, holds, bookings, waiting list, reports. */
final class Store {
    static final long HOLD_MS = 120_000;                       // seat hold lasts 2 minutes
    static volatile DbStrategy strategy = DbStrategy.DB_PESSIMISTIC;
    static final AtomicInteger constraintBlocks = new AtomicInteger(); // double bookings stopped by UNIQUE(active_key)

    record User(long id, String name, String role) { boolean admin() { return role.equals("ADMIN"); } }
    record Theatre(long id, String name, String city) {}
    /** A show = one movie screening in one theatre. theatre is "Name, City" (or "-" for shows not tied to a theatre). */
    record Event(long id, String title, String showTime, String theatre) {}
    record Seat(long id, String label, String category, int price, String status, long heldBy, long holdUntil) {}
    record Booking(String code, String title, String showTime, String seat, String category, int price,
                   String bookedAt, String status, String source, String holder, String theatre) {}
    record Result(boolean ok, String message, int total) {}

    static long now() { return System.currentTimeMillis(); }

    /** Seat tiers by row: A = front row (most expensive), B-C = VIP, D-E = regular, F and beyond = economy. */
    record Tier(String category, String name, int price, String description) {}
    static final Tier FRONT = new Tier("FRONT_ROW", "Front Row", 1000, "closest to the stage, best view, premium price");
    static final Tier VIP = new Tier("VIP", "VIP", 500, "very good view, extra legroom");
    static final Tier REGULAR = new Tier("REGULAR", "Regular", 300, "good view, standard comfort");
    static final Tier ECONOMY = new Tier("ECONOMY", "Economy", 150, "budget seats at the back");
    static final List<Tier> TIERS = List.of(FRONT, VIP, REGULAR, ECONOMY);

    static Tier tierForRow(int r) { return r == 0 ? FRONT : r < 3 ? VIP : r < 5 ? REGULAR : ECONOMY; }

    static Tier tierByCategory(String category) {
        for (Tier t : TIERS) if (t.category().equals(category)) return t;
        return null;
    }

    static void work() { // simulated payment/validation (1 ms) so race windows and lock costs are visible
        try { Thread.sleep(1); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ------------------------------------------------------------------ users
    static String hash(String salt, String pw) {
        try {
            PBEKeySpec spec = new PBEKeySpec(pw.toCharArray(), HexFormat.of().parseHex(salt), 20000, 256);
            return HexFormat.of().formatHex(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Returns the new user, or null if the name is already taken. */
    static User register(String name, String pw, String role) throws SQLException {
        byte[] b = new byte[16]; new SecureRandom().nextBytes(b);
        String salt = HexFormat.of().formatHex(b), h = hash(salt, pw);
        return Db.tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO users(name,salt,password_hash,role) VALUES(?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, name); ps.setString(2, salt); ps.setString(3, h); ps.setString(4, role);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) { rs.next(); return new User(rs.getLong(1), name, role); }
            } catch (SQLException e) { if (Db.isDuplicate(e)) return null; throw e; }
        });
    }

    static User login(String name, String pw) throws SQLException {
        return Db.tx(c -> {
            try (PreparedStatement ps = Db.prep(c, "SELECT id,salt,password_hash,role FROM users WHERE name=?", name);
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                boolean ok = MessageDigest.isEqual(hash(rs.getString(2), pw).getBytes(), rs.getString(3).getBytes());
                return ok ? new User(rs.getLong(1), name, rs.getString(4)) : null;
            }
        });
    }

    static User botUser(String name) throws SQLException {
        User u = login(name, "bot");
        return u != null ? u : register(name, "bot", "CUSTOMER");
    }

    static String userName(Connection c, long id) throws SQLException {
        try (PreparedStatement ps = Db.prep(c, "SELECT name FROM users WHERE id=?", id); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : "user" + id;
        }
    }

    // ------------------------------------------------------------------ shows and seats
    static long createEvent(String title, String time, int rows, int cols, boolean benchmark) throws SQLException {
        return createEvent(null, title, time, rows, cols, benchmark);
    }

    /** Creates a show (a movie in a theatre) with rows x cols seats. theatreId may be null (benchmark / demo shows). */
    static long createEvent(Long theatreId, String title, String time, int rows, int cols, boolean benchmark) throws SQLException {
        return Db.tx(c -> {
            long ev;
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO events(title,show_time,benchmark,theatre_id) VALUES(?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, title); ps.setString(2, time); ps.setBoolean(3, benchmark);
                if (theatreId == null) ps.setNull(4, Types.BIGINT); else ps.setLong(4, theatreId);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) { rs.next(); ev = rs.getLong(1); }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO seats(event_id,row_label,num,category,price) VALUES(?,?,?,?,?)")) {
                for (int r = 0; r < rows; r++) {
                    Tier t = tierForRow(r);
                    String cat = t.category();
                    int price = t.price();
                    for (int n = 1; n <= cols; n++) {
                        ps.setLong(1, ev); ps.setString(2, String.valueOf((char) ('A' + r))); ps.setInt(3, n);
                        ps.setString(4, cat); ps.setInt(5, price); ps.addBatch();
                    }
                }
                ps.executeBatch();
            }
            return ev;
        });
    }

    static void deleteEvent(long ev) throws SQLException {
        Db.tx(c -> {
            Db.update(c, "DELETE FROM waiting_list WHERE event_id=?", ev);
            Db.update(c, "DELETE FROM bookings WHERE event_id=?", ev);
            Db.update(c, "DELETE FROM seats WHERE event_id=?", ev);
            Db.update(c, "DELETE FROM events WHERE id=?", ev);
            return null;
        });
    }

    // ------------------------------------------------------------------ theatres
    static long createTheatre(String name, String city) throws SQLException {
        return Db.tx(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO theatres(name,city) VALUES(?,?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, name); ps.setString(2, city);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) { rs.next(); return rs.getLong(1); }
            }
        });
    }

    static List<Theatre> theatres() throws SQLException {
        return Db.tx(c -> {
            List<Theatre> out = new ArrayList<>();
            try (PreparedStatement ps = Db.prep(c, "SELECT id,name,city FROM theatres ORDER BY id"); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new Theatre(rs.getLong(1), rs.getString(2), rs.getString(3)));
            }
            return out;
        });
    }

    private static final String EVENT_SQL = "SELECT e.id,e.title,e.show_time,CASE WHEN t.id IS NULL THEN '-' ELSE CONCAT(t.name,', ',t.city) END FROM events e "
            + "LEFT JOIN theatres t ON t.id=e.theatre_id WHERE e.benchmark=FALSE ";

    /** All shows (every theatre). */
    static List<Event> events() throws SQLException { return eventQuery(EVENT_SQL + "ORDER BY e.id"); }

    /** The movies showing in one theatre. */
    static List<Event> events(long theatreId) throws SQLException {
        return eventQuery(EVENT_SQL + "AND e.theatre_id=? ORDER BY e.show_time,e.id", theatreId);
    }

    private static List<Event> eventQuery(String sql, Object... args) throws SQLException {
        return Db.tx(c -> {
            List<Event> out = new ArrayList<>();
            try (PreparedStatement ps = Db.prep(c, sql, args); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(new Event(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            }
            return out;
        });
    }

    /** Free seats per show of a theatre: event id -> {free, total}. An expired hold counts as free. */
    static Map<Long, int[]> freeCounts(long theatreId) throws SQLException {
        return Db.tx(c -> {
            Map<Long, int[]> out = new HashMap<>();
            try (PreparedStatement ps = Db.prep(c, "SELECT s.event_id,SUM(CASE WHEN s.status='FREE' OR (s.status='HELD' AND s.hold_until<?) "
                    + "THEN 1 ELSE 0 END),COUNT(*) FROM seats s JOIN events e ON e.id=s.event_id WHERE e.theatre_id=? GROUP BY s.event_id",
                    now(), theatreId); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.put(rs.getLong(1), new int[]{ rs.getInt(2), rs.getInt(3) });
            }
            return out;
        });
    }

    /** Seat map. A hold that has already expired is shown as FREE. */
    static List<Seat> seats(long eventId) throws SQLException {
        return Db.tx(c -> {
            List<Seat> out = new ArrayList<>();
            long now = now();
            try (PreparedStatement ps = Db.prep(c, "SELECT id,CONCAT(row_label,num),category,price,status,COALESCE(held_by,0),"
                    + "COALESCE(hold_until,0) FROM seats WHERE event_id=? ORDER BY row_label,num", eventId);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String st = rs.getString(5); long hu = rs.getLong(7);
                    if (st.equals("HELD") && hu < now) st = "FREE";
                    out.add(new Seat(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4), st, rs.getLong(6), hu));
                }
            }
            return out;
        });
    }

    static List<Long> seatIds(long eventId) throws SQLException {
        return Db.tx(c -> {
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement ps = Db.prep(c, "SELECT id FROM seats WHERE event_id=? ORDER BY id", eventId); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) ids.add(rs.getLong(1));
            }
            return ids;
        });
    }

    static long seatId(long eventId, String label) throws SQLException {
        String s = label.trim().toUpperCase();
        if (s.length() < 2 || !Character.isLetter(s.charAt(0))) throw new IllegalArgumentException("bad seat '" + label + "' (use e.g. B7)");
        int n;
        try { n = Integer.parseInt(s.substring(1)); } catch (NumberFormatException e) { throw new IllegalArgumentException("bad seat '" + label + "'"); }
        long id = Db.tx(c -> Db.scalar(c, "SELECT id FROM seats WHERE event_id=? AND row_label=? AND num=?", eventId, s.substring(0, 1), n));
        if (id < 0) throw new IllegalArgumentException("seat " + s + " does not exist in this show");
        return id;
    }

    static String label(Connection c, long seatId) throws SQLException {
        try (PreparedStatement ps = Db.prep(c, "SELECT CONCAT(row_label,num) FROM seats WHERE id=?", seatId); ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : "?";
        }
    }

    static void audit(Connection c, String action, long seatId, String detail) throws SQLException {
        Db.update(c, "INSERT INTO audit_log(thread_name,action,seat_id,detail) VALUES(?,?,?,?)",
                Thread.currentThread().getName(), action, seatId, detail);
    }

    // ------------------------------------------------------------------ the concurrency core (DB version of the 4 in-memory strategies)
    private static boolean takeable(String st, long heldBy, long holdUntil, long user, long now) {
        return st.equals("FREE") || (st.equals("HELD") && (holdUntil < now || heldBy == user));
    }

    /**
     * Claims one seat (status finalStatus = HELD or BOOKED) using the chosen strategy.
     *  PESSIMISTIC: lock the row first (SELECT ... FOR UPDATE), then check and update   (like PER_SEAT_LOCK)
     *  OPTIMISTIC : read version, do the work, UPDATE ... WHERE version=? and check rows (like CAS)
     *  NO_LOCK    : check and update with no protection (like UNSAFE) - only the UNIQUE constraint saves us
     */
    static boolean acquire(Connection c, DbStrategy s, long seatId, long user, long until, String fin) throws SQLException {
        long now = now(), hb, hu; String st; int ver;
        String sql = "SELECT status,COALESCE(held_by,0),COALESCE(hold_until,0),version FROM seats WHERE id=?"
                + (s == DbStrategy.DB_PESSIMISTIC ? " FOR UPDATE" : "");
        try (PreparedStatement ps = Db.prep(c, sql, seatId); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) return false;
            st = rs.getString(1); hb = rs.getLong(2); hu = rs.getLong(3); ver = rs.getInt(4);
        }
        boolean ok = s == DbStrategy.DB_NO_LOCK ? st.equals("FREE") : takeable(st, hb, hu, user, now);
        if (!ok) return false;
        work();
        Object heldBy = fin.equals("HELD") ? (Object) user : null, holdUntil = fin.equals("HELD") ? (Object) until : null;
        if (s == DbStrategy.DB_OPTIMISTIC)
            return Db.update(c, "UPDATE seats SET status=?,held_by=?,hold_until=?,version=version+1 WHERE id=? AND version=?",
                    fin, heldBy, holdUntil, seatId, ver) == 1;
        Db.update(c, "UPDATE seats SET status=?,held_by=?,hold_until=?,version=version+1 WHERE id=?", fin, heldBy, holdUntil, seatId);
        return true;
    }

    static String insertBooking(Connection c, long seatId, long userId, String source) throws SQLException {
        long event; int price;
        try (PreparedStatement ps = Db.prep(c, "SELECT event_id,price FROM seats WHERE id=?", seatId); ResultSet rs = ps.executeQuery()) {
            rs.next(); event = rs.getLong(1); price = rs.getInt(2);
        }
        String code = "TK" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        Db.update(c, "INSERT INTO bookings(ticket_code,user_id,event_id,seat_id,price,status,source,active_key) VALUES(?,?,?,?,?,'ACTIVE',?,?)",
                code, userId, event, seatId, price, source, seatId);
        return code;
    }

    /** Used by the benchmark: book a seat in one step. */
    static boolean bookNow(DbStrategy s, long userId, long seatId) {
        try {
            return Db.tx(c -> {
                if (!acquire(c, s, seatId, userId, 0, "BOOKED")) return false;
                insertBooking(c, seatId, userId, "BENCH");
                return true;
            });
        } catch (SQLException e) {
            if (Db.isDuplicate(e)) constraintBlocks.incrementAndGet(); // UNIQUE(active_key) refused a double booking
            return false;
        }
    }

    // ------------------------------------------------------------------ booking flow: hold -> pay
    /** Holds several seats all-or-nothing. Locks are always taken in seat-id order, which prevents deadlocks. */
    static Result hold(long userId, long eventId, List<Long> ids) throws SQLException {
        List<Long> sorted = ids.stream().distinct().sorted().toList();
        long until = now() + HOLD_MS;
        DbStrategy s = strategy;
        return Db.tx(c -> {
            int total = 0;
            for (long id : sorted) {
                if (!acquire(c, s, id, userId, until, "HELD")) {
                    String l = label(c, id);
                    c.rollback();
                    return new Result(false, "Seat " + l + " is not available. Nothing was held (all-or-nothing).", 0);
                }
                try (PreparedStatement ps = Db.prep(c, "SELECT price FROM seats WHERE id=?", id); ResultSet rs = ps.executeQuery()) { rs.next(); total += rs.getInt(1); }
                audit(c, "HOLD", id, "user " + userId + " via " + s);
            }
            return new Result(true, sorted.size() + " seat(s) held for 2 minutes.", total);
        });
    }

    /** Pays for held seats. Returns ticket codes, or null if any hold expired (then nothing is booked). */
    static List<String> pay(long userId, List<Long> ids) throws SQLException {
        List<Long> sorted = ids.stream().distinct().sorted().toList();
        return Db.tx(c -> {
            List<String> codes = new ArrayList<>();
            for (long id : sorted) {
                int n = Db.update(c, "UPDATE seats SET status='BOOKED',held_by=NULL,hold_until=NULL,version=version+1 "
                        + "WHERE id=? AND status='HELD' AND held_by=? AND hold_until>=?", id, userId, now());
                if (n != 1) { c.rollback(); return null; }
                codes.add(insertBooking(c, id, userId, "DIRECT"));
                audit(c, "BOOKED", id, "user " + userId);
            }
            return codes;
        });
    }

    static void releaseHolds(long userId, List<Long> ids, List<String> notes) throws SQLException {
        List<Long> sorted = ids.stream().distinct().sorted().toList();
        Db.tx(c -> {
            for (long id : sorted)
                if (Db.update(c, "UPDATE seats SET status='FREE',held_by=NULL,hold_until=NULL,version=version+1 "
                        + "WHERE id=? AND status='HELD' AND held_by=?", id, userId) == 1) {
                    audit(c, "HOLD_RELEASED", id, "user " + userId);
                    promote(c, id, notes);
                }
            return null;
        });
    }

    /** A seat just became free: give it to the first person on its waiting list (if any). */
    private static void promote(Connection c, long seatId, List<String> notes) throws SQLException {
        long wid = -1, uid = -1;
        try (PreparedStatement ps = Db.prep(c, "SELECT id,user_id FROM waiting_list WHERE seat_id=? ORDER BY id LIMIT 1", seatId);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) { wid = rs.getLong(1); uid = rs.getLong(2); }
        }
        if (wid < 0) return;
        Db.update(c, "DELETE FROM waiting_list WHERE id=?", wid);
        Db.update(c, "UPDATE seats SET status='BOOKED',held_by=NULL,hold_until=NULL,version=version+1 WHERE id=?", seatId);
        String code = insertBooking(c, seatId, uid, "WAITLIST");
        String msg = "seat " + label(c, seatId) + " was given to " + userName(c, uid) + " from the waiting list (ticket " + code + ")";
        audit(c, "WAITLIST_GRANT", seatId, msg);
        if (notes != null) notes.add(msg);
    }

    /** Called by the background hold-reaper thread. Returns the labels of freed seats. */
    static List<String> releaseExpired(List<String> notes) throws SQLException {
        return Db.tx(c -> {
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement ps = Db.prep(c, "SELECT id FROM seats WHERE status='HELD' AND hold_until<? ORDER BY id FOR UPDATE", now());
                 ResultSet rs = ps.executeQuery()) { while (rs.next()) ids.add(rs.getLong(1)); }
            List<String> labels = new ArrayList<>();
            for (long id : ids) {
                Db.update(c, "UPDATE seats SET status='FREE',held_by=NULL,hold_until=NULL,version=version+1 WHERE id=?", id);
                labels.add(label(c, id));
                audit(c, "HOLD_EXPIRED", id, "timeout");
                promote(c, id, notes);
            }
            return labels;
        });
    }

    static void startReaper() {
        ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "hold-reaper"); t.setDaemon(true); return t; });
        ex.scheduleWithFixedDelay(() -> {
            try {
                List<String> notes = new ArrayList<>();
                List<String> freed = releaseExpired(notes);
                if (!freed.isEmpty()) {
                    System.out.println("\n[hold-reaper] expired hold(s) released: " + String.join(", ", freed));
                    Concepts.note("Background daemon thread", "the 'hold-reaper' thread (ScheduledExecutorService, every 5 s) freed seats whose 2-minute hold timed out.");
                }
                for (String n : notes) System.out.println("[waiting-list] " + n);
            } catch (Exception ignored) { }
        }, 5, 5, TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------------ cancel, waiting list, history
    static String cancel(long userId, String code, List<String> notes) throws SQLException {
        return Db.tx(c -> {
            long bid = -1, seat = -1;
            try (PreparedStatement ps = Db.prep(c, "SELECT id,seat_id FROM bookings WHERE ticket_code=? AND user_id=? AND status='ACTIVE' FOR UPDATE",
                    code.trim().toUpperCase(), userId); ResultSet rs = ps.executeQuery()) {
                if (rs.next()) { bid = rs.getLong(1); seat = rs.getLong(2); }
            }
            if (bid < 0) return "No active booking of yours with that ticket code.";
            Db.update(c, "UPDATE bookings SET status='CANCELLED',active_key=NULL WHERE id=?", bid);
            Db.update(c, "UPDATE seats SET status='FREE',held_by=NULL,hold_until=NULL,version=version+1 WHERE id=?", seat);
            audit(c, "CANCEL", seat, "ticket " + code);
            int before = notes.size();
            promote(c, seat, notes);
            return "Booking cancelled, seat " + label(c, seat) + " is free again."
                    + (notes.size() > before ? " It was automatically given to the next person on the waiting list." : "");
        });
    }

    static String joinWaitlist(long userId, long eventId, long seatId) throws SQLException {
        return Db.tx(c -> {
            String st = null; long hb = 0, hu = 0;
            try (PreparedStatement ps = Db.prep(c, "SELECT status,COALESCE(held_by,0),COALESCE(hold_until,0) FROM seats WHERE id=? AND event_id=? FOR UPDATE",
                    seatId, eventId); ResultSet rs = ps.executeQuery()) {
                if (rs.next()) { st = rs.getString(1); hb = rs.getLong(2); hu = rs.getLong(3); }
            }
            if (st == null) return "Seat not found.";
            if (st.equals("FREE") || (st.equals("HELD") && hu < now())) return "That seat is free right now. Book it directly.";
            if (st.equals("HELD") && hb == userId) return "You are already holding that seat.";
            if (Db.scalar(c, "SELECT COUNT(*) FROM bookings WHERE seat_id=? AND user_id=? AND status='ACTIVE'", seatId, userId) > 0)
                return "You already own that seat.";
            if (Db.scalar(c, "SELECT COUNT(*) FROM waiting_list WHERE seat_id=? AND user_id=?", seatId, userId) > 0)
                return "You are already on the waiting list for that seat.";
            Db.update(c, "INSERT INTO waiting_list(event_id,seat_id,user_id) VALUES(?,?,?)", eventId, seatId, userId);
            long pos = Db.scalar(c, "SELECT COUNT(*) FROM waiting_list WHERE seat_id=?", seatId);
            return "You are #" + pos + " on the waiting list for seat " + label(c, seatId) + ". It is booked for you automatically if it frees up.";
        });
    }

    private static final String BOOKING_SQL = "SELECT b.ticket_code,e.title,e.show_time,CONCAT(s.row_label,s.num),s.category,b.price,"
            + "b.booked_at,b.status,b.source,u.name,CASE WHEN t.id IS NULL THEN '-' ELSE CONCAT(t.name,', ',t.city) END FROM bookings b JOIN seats s ON s.id=b.seat_id "
            + "JOIN events e ON e.id=b.event_id JOIN users u ON u.id=b.user_id LEFT JOIN theatres t ON t.id=e.theatre_id ";

    private static Booking bookingRow(ResultSet rs) throws SQLException {
        return new Booking(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getInt(6),
                rs.getTimestamp(7).toLocalDateTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")),
                rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11));
    }

    static List<Booking> history(long userId) throws SQLException {
        return Db.tx(c -> {
            List<Booking> out = new ArrayList<>();
            try (PreparedStatement ps = Db.prep(c, BOOKING_SQL + "WHERE b.user_id=? ORDER BY b.id DESC", userId); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(bookingRow(rs));
            }
            return out;
        });
    }

    static Booking ticket(long userId, String code) throws SQLException {
        return Db.tx(c -> {
            try (PreparedStatement ps = Db.prep(c, BOOKING_SQL + "WHERE b.ticket_code=? AND b.user_id=?", code.trim().toUpperCase(), userId);
                 ResultSet rs = ps.executeQuery()) { return rs.next() ? bookingRow(rs) : null; }
        });
    }

    static List<String> activeCodes(long userId) throws SQLException {
        return Db.tx(c -> {
            List<String> out = new ArrayList<>();
            try (PreparedStatement ps = Db.prep(c, "SELECT ticket_code FROM bookings WHERE user_id=? AND status='ACTIVE'", userId); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
            return out;
        });
    }

    // ------------------------------------------------------------------ admin reports
    static String dashboard() throws SQLException {
        return Db.tx(c -> {
            StringBuilder sb = new StringBuilder();
            long rev = Db.scalar(c, "SELECT COALESCE(SUM(price),0) FROM bookings WHERE status='ACTIVE'");
            long act = Db.scalar(c, "SELECT COUNT(*) FROM bookings WHERE status='ACTIVE'");
            long can = Db.scalar(c, "SELECT COUNT(*) FROM bookings WHERE status='CANCELLED'");
            sb.append(String.format("Revenue: Rs.%d from %d active tickets (%d cancelled)%n%nOccupancy per theatre:%n", rev, act, can));
            try (PreparedStatement ps = Db.prep(c, "SELECT CASE WHEN t.id IS NULL THEN '(shows without a theatre)' ELSE CONCAT(t.name,' (',t.city,')') END,COUNT(DISTINCT e.id),COUNT(*),"
                    + "SUM(CASE WHEN s.status='BOOKED' THEN 1 ELSE 0 END) FROM events e JOIN seats s ON s.event_id=e.id "
                    + "LEFT JOIN theatres t ON t.id=e.theatre_id WHERE e.benchmark=FALSE GROUP BY t.id,t.name,t.city ORDER BY t.id IS NULL,t.id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) sb.append(String.format("  %-38s %2d movie(s)  %5d/%-5d seats booked  (%.1f%%)%n", rs.getString(1), rs.getLong(2),
                        rs.getLong(4), rs.getLong(3), 100.0 * rs.getLong(4) / rs.getLong(3)));
            }
            sb.append(String.format("%nBusiest shows:%n"));
            try (PreparedStatement ps = Db.prep(c, "SELECT e.title,CASE WHEN t.id IS NULL THEN '-' ELSE CONCAT(t.name,', ',t.city) END,e.show_time,COUNT(*),"
                    + "SUM(CASE WHEN s.status='BOOKED' THEN 1 ELSE 0 END) AS booked FROM events e JOIN seats s ON s.event_id=e.id "
                    + "LEFT JOIN theatres t ON t.id=e.theatre_id WHERE e.benchmark=FALSE GROUP BY e.id,e.title,t.id,t.name,t.city,e.show_time "
                    + "HAVING SUM(CASE WHEN s.status='BOOKED' THEN 1 ELSE 0 END)>0 ORDER BY booked DESC,e.id LIMIT 5");
                 ResultSet rs = ps.executeQuery()) {
                boolean any = false;
                while (rs.next()) { any = true; sb.append(String.format("  %-22s %-30s %-16s %3d/%-3d booked%n", rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getLong(5), rs.getLong(4))); }
                if (!any) sb.append("  (no bookings yet)\n");
            }
            sb.append(String.format("%nRevenue by seat category:%n"));
            try (PreparedStatement ps = Db.prep(c, "SELECT s.category,COUNT(*),SUM(b.price) FROM bookings b JOIN seats s ON s.id=b.seat_id "
                    + "JOIN events e ON e.id=b.event_id WHERE b.status='ACTIVE' AND e.benchmark=FALSE GROUP BY s.category ORDER BY SUM(b.price) DESC");
                 ResultSet rs = ps.executeQuery()) {
                boolean any = false;
                while (rs.next()) { any = true; sb.append(String.format("  %-10s %3d ticket(s)   Rs.%d%n", rs.getString(1), rs.getLong(2), rs.getLong(3))); }
                if (!any) sb.append("  (no bookings yet)\n");
            }
            sb.append(String.format("%nMost popular seats (all bookings, incl. cancelled):%n"));
            try (PreparedStatement ps = Db.prep(c, "SELECT e.title,CONCAT(s.row_label,s.num),COUNT(*) AS cnt FROM bookings b JOIN seats s ON s.id=b.seat_id "
                    + "JOIN events e ON e.id=b.event_id WHERE e.benchmark=FALSE GROUP BY e.title,s.id,s.row_label,s.num ORDER BY cnt DESC,e.title LIMIT 5");
                 ResultSet rs = ps.executeQuery()) {
                boolean any = false;
                while (rs.next()) { any = true; sb.append(String.format("  %-24s seat %-4s %d booking(s)%n", rs.getString(1), rs.getString(2), rs.getLong(3))); }
                if (!any) sb.append("  (no bookings yet)\n");
            }
            long dbl = Db.scalar(c, "SELECT COUNT(*) FROM (SELECT seat_id FROM bookings WHERE status='ACTIVE' GROUP BY seat_id HAVING COUNT(*)>1) AS t");
            sb.append(String.format("%nDouble-booked seats in database: %d   |   in-memory lab: %d%n", dbl, Lab.service.doubleBookings()));
            return sb.toString();
        });
    }

    static String auditLog(int n) throws SQLException {
        return Db.tx(c -> {
            StringBuilder sb = new StringBuilder();
            try (PreparedStatement ps = Db.prep(c, "SELECT ts,thread_name,action,seat_id,detail FROM audit_log ORDER BY id DESC LIMIT ?", n); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) sb.append(String.format("%s  %-12s %-14s seat#%-5d %s%n",
                        rs.getTimestamp(1).toLocalDateTime().format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")),
                        rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5) == null ? "" : rs.getString(5)));
            }
            return sb.length() == 0 ? "(audit log is empty)\n" : sb.toString();
        });
    }

    // ------------------------------------------------------------------ benchmark storage
    static void saveRun(String strat, int seats, int attempts, int threads, int ok, int booked, int doubles, int blocked, long ms) throws SQLException {
        Db.tx(c -> Db.update(c, "INSERT INTO benchmark_runs(strategy,seats,attempts,threads,successes,seats_booked,doubles,blocked,time_ms) VALUES(?,?,?,?,?,?,?,?,?)",
                strat, seats, attempts, threads, ok, booked, doubles, blocked, ms));
    }

    static String runsTable(int limit) throws SQLException {
        return Db.tx(c -> {
            StringBuilder sb = new StringBuilder(String.format("%-16s %-15s %5s %8s %8s %6s %7s %7s%n", "WHEN", "STRATEGY", "SEATS", "ATTEMPTS", "SUCCESS", "DOUBLE", "BLOCKED", "TIME_MS"));
            try (PreparedStatement ps = Db.prep(c, "SELECT run_at,strategy,seats,attempts,successes,doubles,blocked,time_ms FROM benchmark_runs ORDER BY id DESC LIMIT ?", limit);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) sb.append(String.format("%-16s %-15s %5d %8d %8d %6d %7d %7d%n",
                        rs.getTimestamp(1).toLocalDateTime().format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")), rs.getString(2),
                        rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getLong(8)));
            }
            return sb.toString();
        });
    }

    static String compareTable() throws SQLException {
        return Db.tx(c -> {
            StringBuilder sb = new StringBuilder(String.format("%-15s %5s %9s %8s %8s %11s %8s%n", "STRATEGY", "RUNS", "AVG_MS", "MIN_MS", "MAX_MS", "TOTAL_DOUBLE", "BLOCKED"));
            try (PreparedStatement ps = Db.prep(c, "SELECT strategy,COUNT(*),AVG(time_ms),MIN(time_ms),MAX(time_ms),SUM(doubles),SUM(blocked) "
                    + "FROM benchmark_runs GROUP BY strategy ORDER BY AVG(time_ms)"); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) sb.append(String.format("%-15s %5d %9.0f %8d %8d %11d %8d%n", rs.getString(1), rs.getLong(2), rs.getDouble(3),
                        rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7)));
            }
            return sb.toString();
        });
    }

    static int exportCsv(java.nio.file.Path file) throws Exception {
        return Db.tx(c -> {
            StringBuilder sb = new StringBuilder("run_at,strategy,seats,attempts,threads,successes,seats_booked,doubles,blocked,time_ms\n");
            int n = 0;
            try (PreparedStatement ps = Db.prep(c, "SELECT run_at,strategy,seats,attempts,threads,successes,seats_booked,doubles,blocked,time_ms FROM benchmark_runs ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    n++;
                    for (int i = 1; i <= 10; i++) sb.append(rs.getString(i)).append(i < 10 ? "," : "\n");
                }
            }
            try { java.nio.file.Files.writeString(file, sb.toString()); } catch (java.io.IOException e) { throw new SQLException(e); }
            return n;
        });
    }

    static int countBooked(long ev) throws SQLException {
        return Db.tx(c -> (int) Db.scalar(c, "SELECT COUNT(*) FROM seats WHERE event_id=? AND status='BOOKED'", ev));
    }

    static int doubleBookedSeats(long ev) throws SQLException {
        return Db.tx(c -> (int) Db.scalar(c, "SELECT COUNT(*) FROM (SELECT seat_id FROM bookings WHERE event_id=? AND status='ACTIVE' GROUP BY seat_id HAVING COUNT(*)>1) AS t", ev));
    }
}
