import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;

/** Ticket Booking System - terminal application.  Usage: java Main   |   java Main stress */
public class Main {
    public static void main(String[] args) throws Exception {
        Db.init();
        Store.startReaper();
        if (args.length > 0 && args[0].equals("stress")) { StressTest.printAll(200, 1000, 64); return; }
        Scanner in = new Scanner(System.in);
        System.out.println("=====================================================");
        System.out.println("   TICKET BOOKING SYSTEM  (Java threads + H2 database)");
        System.out.println("=====================================================");
        System.out.println("Demo accounts:  admin / admin123   |   alice / alice123");
        while (true) {
            System.out.println();
            System.out.println("--- Main menu ---");
            System.out.println("1) Login");
            System.out.println("2) Register");
            System.out.println("3) Concurrency lab (in-memory strategies, no login)");
            System.out.println("4) Benchmarks (all strategies incl. database)");
            System.out.println("5) Concepts used in this project (deadlock, locking, threads ...)");
            System.out.println("6) Concept messages while using the app: " + (Concepts.on ? "ON (switch off)" : "OFF (switch on)"));
            System.out.println("0) Exit");
            String c = ask(in, "> ");
            if (c == null || c.equals("0")) { System.out.println("Bye."); System.exit(0); }
            try {
                switch (c) {
                    case "1" -> {
                        Store.User u = Store.login(ask(in, "Username: "), ask(in, "Password: "));
                        if (u == null) System.out.println("Wrong username or password.");
                        else {
                            System.out.println("Login successful. Welcome, " + u.name() + "!");
                            Concepts.note("Password hashing", "your password was checked by hashing it with PBKDF2 + salt and comparing hashes (plain text is never stored).");
                            if (u.admin()) admin(in, u); else customer(in, u);
                        }
                    }
                    case "2" -> {
                        String name = ask(in, "Choose a username: "), pw = ask(in, "Choose a password (min 4 chars): ");
                        if (name.isBlank() || pw.length() < 4) System.out.println("Username required and password needs 4+ characters.");
                        else if (Store.register(name, pw, "CUSTOMER") == null) System.out.println("That username is taken.");
                        else {
                            System.out.println("Account created. Logging you in...");
                            Store.User nu = Store.login(name, pw);
                            if (nu != null) customer(in, nu);
                        }
                    }
                    case "3" -> Lab.menu(in);
                    case "4" -> benchmarks(in);
                    case "5" -> Concepts.printAll();
                    case "6" -> { Concepts.on = !Concepts.on; System.out.println("Concept messages are now " + (Concepts.on ? "ON" : "OFF") + "."); }
                    default -> System.out.println("Unknown option.");
                }
            } catch (Exception e) { report(e); }
        }
    }

    // ------------------------------------------------------------------ helpers
    static String ask(Scanner in, String prompt) {
        System.out.print(prompt);
        return in.hasNextLine() ? in.nextLine().trim() : null;
    }

    static void report(Exception e) {
        if (e instanceof SQLException s && (Db.isDeadlock(s) || Db.isLockTimeout(s)))
            System.out.println("The database was busy (lock conflict). Nothing was changed - please try again.");
        else System.out.println("Error: " + e.getMessage());
    }

    /** Step 1: choose one of the theatres (each is in a city in India). */
    static Store.Theatre pickTheatre(Scanner in) throws SQLException {
        List<Store.Theatre> ts = Store.theatres();
        if (ts.isEmpty()) { System.out.println("No theatres yet."); return null; }
        System.out.println();
        System.out.println("Theatres:");
        for (int i = 0; i < ts.size(); i++) System.out.printf("  %2d) %-22s %s%n", i + 1, ts.get(i).name(), ts.get(i).city());
        String s = ask(in, "Theatre number (blank = back): ");
        if (s == null || s.isBlank()) return null;
        try {
            int n = Integer.parseInt(s);
            if (n >= 1 && n <= ts.size()) return ts.get(n - 1);
        } catch (NumberFormatException ignored) { }
        System.out.println("No such theatre.");
        return null;
    }

    /** Step 2: choose a movie showing in that theatre (movie 1 ... movie 10). */
    static Store.Event pickMovie(Scanner in, Store.Theatre t) throws SQLException {
        List<Store.Event> evs = Store.events(t.id());
        if (evs.isEmpty()) { System.out.println("No movies are showing at " + t.name() + " yet."); return null; }
        Map<Long, int[]> free = Store.freeCounts(t.id());
        System.out.println();
        System.out.println("Movies at " + t.name() + ", " + t.city() + ":");
        for (int i = 0; i < evs.size(); i++) {
            Store.Event e = evs.get(i);
            int[] f = free.getOrDefault(e.id(), new int[]{ 0, 0 });
            System.out.printf("  Movie %-3s %-22s %-16s  %3d/%d seats free%s%n", (i + 1) + ")", e.title(), e.showTime(), f[0], f[1],
                    f[0] == 0 ? "  HOUSEFULL" : "");
        }
        String s = ask(in, "Movie number (blank = back): ");
        if (s == null || s.isBlank()) return null;
        try {
            int n = Integer.parseInt(s);
            if (n >= 1 && n <= evs.size()) return evs.get(n - 1);
        } catch (NumberFormatException ignored) { }
        System.out.println("No such movie.");
        return null;
    }

    /** Theatre -> movie. Returns the chosen show, or null if the user went back. */
    static Store.Event pickEvent(Scanner in) throws SQLException {
        while (true) {
            Store.Theatre t = pickTheatre(in);
            if (t == null) return null;
            Store.Event ev = pickMovie(in, t);
            if (ev != null) return ev;
        }
    }

    static void printMap(Store.Event ev, long me) throws SQLException {
        List<Store.Seat> seats = Store.seats(ev.id());
        Map<String, List<Store.Seat>> rows = new LinkedHashMap<>();
        Map<String, Integer> prices = new LinkedHashMap<>();
        int cols = 0, free = 0;
        for (Store.Seat s : seats) {
            rows.computeIfAbsent(s.label().substring(0, 1), k -> new ArrayList<>()).add(s);
            prices.putIfAbsent(s.category(), s.price());
            cols = Math.max(cols, rows.get(s.label().substring(0, 1)).size());
            if (s.status().equals("FREE")) free++;
        }
        System.out.println();
        System.out.println(ev.title() + "  -  " + ev.theatre() + "  -  " + ev.showTime());
        System.out.println("                [ SCREEN ]");
        System.out.print("      ");
        for (int c = 1; c <= cols; c++) System.out.printf("%-3d", c);
        System.out.println();
        for (var e : rows.entrySet()) {
            System.out.printf("%s %-4.3s", e.getKey(), e.getValue().get(0).category());
            for (Store.Seat s : e.getValue())
                System.out.print(switch (s.status()) {
                    case "BOOKED" -> "X  ";
                    case "HELD" -> (s.heldBy() == me ? "M  " : "H  ");
                    default -> ".  "; });
            System.out.println();
        }
        System.out.println(". free   X booked   H held by someone   M held by you");
        StringBuilder p = new StringBuilder("Prices: ");
        prices.forEach((k, v) -> p.append(k).append(" Rs.").append(v).append("   "));
        System.out.println(p);
        System.out.println("(FRO = Front Row, VIP, REG = Regular, ECO = Economy; row A is the front row)");
        System.out.println("Free seats: " + free + " of " + seats.size());
    }

    static void printTicket(Store.Booking b) {
        String[] lines = { "TICKET  " + b.code(), b.title(), b.theatre(), b.showTime(), "Seat " + b.seat() + " (" + b.category() + ")   Rs." + b.price(),
                "Holder: " + b.holder() + "   Status: " + b.status() };
        int w = Arrays.stream(lines).mapToInt(String::length).max().getAsInt() + 2;
        System.out.println("+" + "-".repeat(w) + "+");
        for (String l : lines) System.out.println("| " + l + " ".repeat(w - l.length() - 1) + "|");
        System.out.println("+" + "-".repeat(w) + "+");
    }

    static List<Long> parseSeats(Store.Event ev, String line) throws SQLException {
        List<Long> ids = new ArrayList<>();
        for (String tok : line.split("[,\\s]+")) if (!tok.isBlank()) ids.add(Store.seatId(ev.id(), tok));
        if (ids.isEmpty()) throw new IllegalArgumentException("no seats entered");
        return ids;
    }

    static void notes(List<String> notes) { for (String n : notes) System.out.println("[waiting-list] " + n); }

    // ------------------------------------------------------------------ customer
    static void customer(Scanner in, Store.User u) {
        while (true) {
            System.out.println();
            System.out.println("--- Customer: " + u.name() + " ---   (database locking: " + Store.strategy + ")");
            System.out.println("1) Browse theatres, movies and seat maps (and book from the map)");
            System.out.println("2) Book a seat  (theatre -> movie -> seat)");
            System.out.println("3) Book by category  (see prices, auto-pick the best seats)");
            System.out.println("4) My bookings");
            System.out.println("5) View / print a ticket");
            System.out.println("6) Cancel a booking");
            System.out.println("7) Join the waiting list for a taken seat");
            System.out.println("8) Concepts used in this project");
            System.out.println("0) Logout");
            String c = ask(in, "> ");
            if (c == null || c.equals("0")) return;
            try {
                switch (c) {
                    case "1", "2" -> bookBySeat(in, u);   // browsing a seat map now also lets you book from it
                    case "3" -> bookSeats(in, u);
                    case "4" -> {
                        List<Store.Booking> h = Store.history(u.id());
                        if (h.isEmpty()) { System.out.println("No bookings yet."); break; }
                        System.out.printf("%-12s %-20s %-30s %-16s %-5s %-9s %6s  %-10s%n", "TICKET", "MOVIE", "THEATRE", "SHOW TIME", "SEAT",
                                "CATEGORY", "PRICE", "STATUS");
                        for (Store.Booking b : h) System.out.printf("%-12s %-20.20s %-30.30s %-16s %-5s %-9s %6d  %-10s%s%n", b.code(), b.title(),
                                b.theatre(), b.showTime(), b.seat(), b.category(), b.price(), b.status(),
                                b.source().equals("WAITLIST") ? "  (from waiting list)" : "");
                    }
                    case "5" -> {
                        Store.Booking b = Store.ticket(u.id(), ask(in, "Ticket code: "));
                        if (b == null) System.out.println("Ticket not found."); else printTicket(b);
                    }
                    case "6" -> {
                        List<String> n = new ArrayList<>();
                        System.out.println(Store.cancel(u.id(), ask(in, "Ticket code to cancel: "), n));
                        Concepts.note("Atomic transaction", "cancelling the ticket, freeing the seat and giving it to the waiting list happen in ONE transaction.");
                        notes(n);
                    }
                    case "8" -> Concepts.printAll();
                    case "7" -> {
                        Store.Event ev = pickEvent(in);
                        if (ev == null) break;
                        printMap(ev, u.id());
                        Concepts.note("FIFO queue", "the waiting list is first-come-first-served: when the seat frees up, the first person in the queue gets it.");
                        System.out.println(Store.joinWaitlist(u.id(), ev.id(), Store.seatId(ev.id(), ask(in, "Seat to wait for: "))));
                    }
                    default -> System.out.println(c.matches("(?i)[A-Z]\\d{1,2}(\\s.*)?")
                            ? "\"" + c + "\" looks like a seat. To book it, choose 2 here, then the theatre and movie, then type the seat."
                            : "Unknown option. Type a number from the menu (0-8).");
                }
            } catch (Exception e) { report(e); }
        }
    }

    /** Booking flow: pick a show -> pick a seat category (prices shown) -> pick quantity and seats -> see the bill -> hold -> pay. */
    static void bookSeats(Scanner in, Store.User u) throws Exception {
        Store.Event ev = pickEvent(in);
        if (ev == null) return;
        printMap(ev, u.id());

        // 1. Ask which kind of seat the customer wants, with prices and availability
        List<Store.Seat> all = Store.seats(ev.id());
        System.out.println();
        System.out.println("Choose a seat category:");
        System.out.printf("  %-3s %-11s %-9s %-12s %-8s %s%n", "#", "CATEGORY", "PRICE", "ROWS", "FREE", "DESCRIPTION");
        List<Store.Tier> offered = new ArrayList<>();
        for (Store.Tier t : Store.TIERS) {
            List<Store.Seat> inTier = all.stream().filter(s -> s.category().equals(t.category())).toList();
            if (inTier.isEmpty()) continue;
            offered.add(t);
            long free = inTier.stream().filter(s -> s.status().equals("FREE")).count();
            String rows = inTier.get(0).label().charAt(0) + (rowsOf(inTier).length() > 1 ? "-" + rowsOf(inTier).charAt(rowsOf(inTier).length() - 1) : "");
            System.out.printf("  %-3d %-11s Rs.%-6d %-12s %-8s %s%n", offered.size(), t.name(), t.price(), rows, free + "/" + inTier.size(), t.description());
        }
        String pick = ask(in, "Category number (blank = back): ");
        if (pick == null || pick.isBlank()) return;
        int idx;
        try { idx = Integer.parseInt(pick); } catch (NumberFormatException e) { idx = 0; }
        if (idx < 1 || idx > offered.size()) { System.out.println("No such category."); return; }
        Store.Tier tier = offered.get(idx - 1);
        List<Store.Seat> freeSeats = all.stream().filter(s -> s.category().equals(tier.category()) && s.status().equals("FREE")).toList();
        if (freeSeats.isEmpty()) {
            System.out.println("Sorry, " + tier.name() + " is sold out for this show. Try another category or join a waiting list (customer menu 7).");
            return;
        }
        System.out.println();
        System.out.println(tier.name() + " seats at Rs." + tier.price() + " each. Free seats:");
        System.out.println("  " + freeSeats.stream().map(Store.Seat::label).collect(java.util.stream.Collectors.joining(" ")));

        // 2. How many, and which seats (or let the system choose the best ones)
        String q = ask(in, "How many tickets? (blank = back): ");
        if (q == null || q.isBlank()) return;
        int qty;
        try { qty = Integer.parseInt(q); } catch (NumberFormatException e) { System.out.println("Please enter a number."); return; }
        if (qty < 1 || qty > freeSeats.size()) { System.out.println("Please choose between 1 and " + freeSeats.size() + " tickets."); return; }
        String line = ask(in, "Seats, e.g. " + freeSeats.get(0).label() + (qty > 1 ? " " + freeSeats.get(1).label() : "")
                + " (Enter = auto-pick the best " + qty + " together): ");
        List<Long> ids;
        if (line == null || line.isBlank()) {
            ids = bestSeats(freeSeats, qty);
            System.out.println("Auto-picked: " + ids.stream().map(id -> labelOf(all, id)).collect(java.util.stream.Collectors.joining(" ")));
        } else {
            ids = parseSeats(ev, line);
            if (ids.size() != qty) { System.out.println("You asked for " + qty + " ticket(s) but entered " + ids.size() + " seat(s)."); return; }
            for (long id : ids) {
                Store.Seat s = all.stream().filter(x -> x.id() == id).findFirst().orElse(null);
                if (s == null || !s.category().equals(tier.category())) {
                    System.out.println("Seat " + (s == null ? "?" : s.label()) + " is not in the " + tier.name() + " category. Nothing was held.");
                    return;
                }
            }
        }

        // 3. Show the bill and ask for confirmation before holding anything
        System.out.println();
        System.out.println("---- Your order ----");
        System.out.println(ev.title() + "  -  " + ev.theatre() + "  -  " + ev.showTime());
        int total = 0;
        for (long id : ids) {
            Store.Seat s = all.stream().filter(x -> x.id() == id).findFirst().get();
            System.out.printf("  Seat %-4s %-10s Rs.%d%n", s.label(), tier.name(), s.price());
            total += s.price();
        }
        System.out.println("  " + "-".repeat(28));
        System.out.printf("  TOTAL (%d ticket%s)        Rs.%d%n", ids.size(), ids.size() == 1 ? "" : "s", total);
        String go = ask(in, "Hold these seats for 2 minutes and continue to payment? (y/n): ");
        if (go == null || !go.equalsIgnoreCase("y")) { System.out.println("Cancelled. Nothing was held."); return; }

        holdAndPay(in, u, ev, ids);
    }

    /** Holds the seats (all-or-nothing), then asks for payment. Returns true when the seats are booked. */
    static boolean holdAndPay(Scanner in, Store.User u, Store.Event ev, List<Long> ids) throws Exception {
        Concepts.note("Critical section", "holding a seat is the critical section - only one thread at a time may change a seat.");
        Concepts.forDbStrategy(Store.strategy);
        if (ids.size() > 1) {
            Concepts.note("Deadlock prevention (resource ordering)", "your " + ids.size()
                    + " seats are locked in sorted seat-id order, so two customers can never wait for each other in a circle.");
            Concepts.note("Atomicity (all-or-nothing)", "either ALL " + ids.size() + " seats are held, or the transaction is rolled back and none are.");
        }
        Concepts.note("Producer-consumer", "a database connection was borrowed from the pool (BlockingQueue) and is returned after the transaction.");
        Store.Result r = Store.hold(u.id(), ev.id(), ids);
        if (!r.ok()) {
            System.out.println("Sorry! " + r.message() + " Someone else took it a moment ago.");
            Concepts.note("Race condition handled", "another thread locked the seat first; your transaction was rolled back, so no double booking.");
            return false;
        }
        System.out.println(r.message());
        Concepts.note("Timeout / lease", "the hold expires in 2 minutes; the background daemon thread 'hold-reaper' (ScheduledExecutorService) frees it if you don't pay.");
        System.out.println("Total to pay: Rs." + r.total() + ". Pay within 2 minutes or the seats are released automatically.");
        String yes = ask(in, "Pay Rs." + r.total() + " now? (y/n): ");
        if (yes != null && yes.equalsIgnoreCase("y")) {
            List<String> codes = Store.pay(u.id(), ids);
            if (codes == null) { System.out.println("Your hold expired before payment. Nothing was booked."); return false; }
            System.out.println("Payment of Rs." + r.total() + " accepted. Your seats are booked! Your tickets:");
            Concepts.note("Transaction commit (ACID)", "seat status + ticket rows were saved together with COMMIT; "
                    + "the UNIQUE(active_key) constraint guarantees no seat is ever booked twice.");
            for (String code : codes) printTicket(Store.ticket(u.id(), code));
            return true;
        }
        List<String> n = new ArrayList<>();
        Store.releaseHolds(u.id(), ids, n);
        System.out.println("Seats released. Nothing was booked.");
        Concepts.note("Releasing locks / resources", "the held seats were set back to FREE so other threads can take them.");
        notes(n);
        return false;
    }

    /**
     * Simple booking: theatre -> movie -> seat map of 100 seats -> type a seat.
     * If the seat is free it is booked; if it is already taken a message says so and the user can pick another one.
     */
    static void bookBySeat(Scanner in, Store.User u) throws Exception {
        Store.Event ev = pickEvent(in);
        if (ev == null) return;
        while (true) {
            printMap(ev, u.id());
            String line = ask(in, "Type a seat to book it, e.g. C5 (several: C5 C6). Press Enter to go back: ");
            if (line == null || line.isBlank()) return;
            List<Store.Seat> all = Store.seats(ev.id());     // fresh state from the database
            List<Store.Seat> chosen = new ArrayList<>();
            boolean problem = false;
            for (String tok : line.toUpperCase().split("[,\\s]+")) {
                if (tok.isBlank()) continue;
                Store.Seat s = all.stream().filter(x -> x.label().equals(tok)).findFirst().orElse(null);
                if (s == null) {
                    System.out.println("Seat " + tok + " does not exist. Use a row letter and a seat number, e.g. A1 or J10.");
                    problem = true;
                } else if (s.status().equals("BOOKED")) {
                    System.out.println("Sorry, seat " + tok + " is already booked. Please choose another seat.");
                    Concepts.note("Shared resource", "a seat is a shared resource; once BOOKED it cannot be given to another user.");
                    problem = true;
                } else if (s.status().equals("HELD") && s.heldBy() != u.id()) {
                    System.out.println("Sorry, seat " + tok + " is being booked by another customer right now. Please choose another seat.");
                    Concepts.note("Mutual exclusion", "another user is holding this seat (inside their critical section), so you cannot take it.");
                    problem = true;
                } else if (!chosen.contains(s)) chosen.add(s);
            }
            if (problem) { System.out.println("Nothing was booked. Try again."); continue; }
            if (chosen.isEmpty()) continue;

            System.out.println();
            System.out.println("---- Your order ----");
            System.out.println(ev.title() + "  -  " + ev.theatre() + "  -  " + ev.showTime());
            int total = 0;
            for (Store.Seat s : chosen) {
                Store.Tier t = Store.tierByCategory(s.category());
                System.out.printf("  Seat %-4s %-10s Rs.%d%n", s.label(), t == null ? s.category() : t.name(), s.price());
                total += s.price();
            }
            System.out.printf("  TOTAL (%d ticket%s)  Rs.%d%n", chosen.size(), chosen.size() == 1 ? "" : "s", total);
            String go = ask(in, "Seat(s) available. Book now? (y/n): ");
            if (go == null || !go.equalsIgnoreCase("y")) { System.out.println("Cancelled. Nothing was booked."); continue; }
            holdAndPay(in, u, ev, chosen.stream().map(Store.Seat::id).toList());
            String more = ask(in, "Book another seat for this movie? (y/n): ");
            if (more == null || !more.equalsIgnoreCase("y")) return;
        }
    }

    /** Distinct row letters of a category, in order, e.g. "BC". */
    private static String rowsOf(List<Store.Seat> seats) {
        StringBuilder sb = new StringBuilder();
        for (Store.Seat s : seats) { char r = s.label().charAt(0); if (sb.indexOf(String.valueOf(r)) < 0) sb.append(r); }
        return sb.toString();
    }

    private static String labelOf(List<Store.Seat> all, long id) {
        for (Store.Seat s : all) if (s.id() == id) return s.label();
        return "?";
    }

    /** Picks qty free seats: prefers a run of neighbouring seats in the same row (nearest the stage first), else the first free seats. */
    private static List<Long> bestSeats(List<Store.Seat> freeSeats, int qty) {
        for (int i = 0; i + qty <= freeSeats.size(); i++) {
            boolean together = true;
            for (int k = 1; k < qty && together; k++) {
                String a = freeSeats.get(i + k - 1).label(), b = freeSeats.get(i + k).label();
                together = a.charAt(0) == b.charAt(0) && Integer.parseInt(b.substring(1)) == Integer.parseInt(a.substring(1)) + 1;
            }
            if (together) return freeSeats.subList(i, i + qty).stream().map(Store.Seat::id).toList();
        }
        return freeSeats.subList(0, qty).stream().map(Store.Seat::id).toList();
    }

    // ------------------------------------------------------------------ admin
    static void admin(Scanner in, Store.User u) {
        while (true) {
            System.out.println();
            System.out.println("--- Admin: " + u.name() + " ---   (database locking: " + Store.strategy + ")");
            System.out.println("1) Dashboard (revenue, occupancy, popular seats, double bookings)");
            System.out.println("2) Add a movie to a theatre");
            System.out.println("3) Live bot simulation (many threads booking and cancelling)");
            System.out.println("4) Deadlock demo (unsorted vs sorted seat locking)");
            System.out.println("5) Audit log (last 20 actions)");
            System.out.println("6) Benchmarks");
            System.out.println("7) Concurrency lab (in-memory)");
            System.out.println("8) Switch database locking strategy (pessimistic / optimistic)");
            System.out.println("9) Seat map of a show");
            System.out.println("10) Add a new theatre");
            System.out.println("11) Concepts used in this project");
            System.out.println("0) Logout");
            String c = ask(in, "> ");
            if (c == null || c.equals("0")) return;
            try {
                switch (c) {
                    case "1" -> System.out.println("\n" + Store.dashboard());
                    case "2" -> {
                        Store.Theatre t = pickTheatre(in);
                        if (t == null) break;
                        String title = ask(in, "Movie title: "), time = ask(in, "Date and time (e.g. 2026-12-31 20:00): ");
                        String r = ask(in, "Rows (1-26, Enter = 10): "), k = ask(in, "Seats per row (1-30, Enter = 10): ");
                        int rows = r.isBlank() ? 10 : Integer.parseInt(r), cols = k.isBlank() ? 10 : Integer.parseInt(k);
                        if (title.isBlank() || rows < 1 || rows > 26 || cols < 1 || cols > 30) throw new IllegalArgumentException("invalid input");
                        Store.createEvent(t.id(), title, time, rows, cols, false);
                        System.out.println("Added \"" + title + "\" to " + t.name() + ", " + t.city() + " with " + rows * cols + " seats.");
                    }
                    case "11" -> Concepts.printAll();
                    case "10" -> {
                        String name = ask(in, "Theatre name: "), city = ask(in, "City: ");
                        if (name.isBlank() || city.isBlank()) throw new IllegalArgumentException("name and city are required");
                        Store.createTheatre(name, city);
                        System.out.println("Theatre added. Use admin menu 2 to add movies to it.");
                    }
                    case "3" -> bots(in);
                    case "4" -> {
                        Concepts.note("Deadlock", "Alice locks seat 1 and waits for seat 2; Bob locks seat 2 and waits for seat 1 = CIRCULAR WAIT. "
                                + "Coffman conditions: mutual exclusion, hold and wait, no preemption, circular wait.");
                        DeadlockDemo.run(false);
                        Concepts.note("Deadlock detection & recovery", "the database detected the cycle and rolled back one transaction (the victim).");
                        System.out.println();
                        Concepts.note("Deadlock prevention (resource ordering)", "both lock seats in the SAME sorted order, so circular wait can never happen.");
                        DeadlockDemo.run(true);
                    }
                    case "5" -> System.out.println("\n" + Store.auditLog(20));
                    case "6" -> benchmarks(in);
                    case "7" -> Lab.menu(in);
                    case "8" -> {
                        Store.strategy = Store.strategy == DbStrategy.DB_PESSIMISTIC ? DbStrategy.DB_OPTIMISTIC : DbStrategy.DB_PESSIMISTIC;
                        System.out.println("Database locking is now " + Store.strategy);
                        Concepts.forDbStrategy(Store.strategy);
                    }
                    case "9" -> { Store.Event ev = pickEvent(in); if (ev != null) printMap(ev, u.id()); }
                    default -> System.out.println("Unknown option.");
                }
            } catch (Exception e) { report(e); }
        }
    }

    static void bots(Scanner in) throws Exception {
        int n = Integer.parseInt(ask(in, "Number of bot users (1-50): "));
        if (n < 1 || n > 50) throw new IllegalArgumentException("must be 1-50");
        Bots bots = new Bots();
        Concepts.note("Multithreading", n + " bot threads now run at the same time, all competing for the same seats.");
        Concepts.note("wait / notify", "pause makes every bot call pauseLock.wait(); resume wakes them all with notifyAll().");
        Concepts.note("volatile + AtomicInteger", "the running/paused flags are volatile so every thread sees changes; counters are AtomicInteger.");
        bots.start(n);
        System.out.println("Bots running with " + Store.strategy + ".  Type: p = pause, r = resume, s = stop, Enter = status");
        while (true) {
            String c = ask(in, "");
            if (c == null) c = "s";
            switch (c.toLowerCase()) {
                case "p" -> { bots.pause(); System.out.println("-- paused --"); }
                case "r" -> { bots.resume(); System.out.println("-- resumed --"); }
                case "s" -> {
                    bots.stop();
                    System.out.println("Stopped. booked=" + bots.booked + " lost-races/taken=" + bots.lost + " cancelled=" + bots.cancelled);
                    System.out.println(Store.dashboard().lines().filter(l -> l.startsWith("Double")).findFirst().orElse(""));
                    return;
                }
                default -> System.out.println("-- " + (bots.isPaused() ? "paused" : "running") + ": booked=" + bots.booked + " lost=" + bots.lost + " cancelled=" + bots.cancelled);
            }
        }
    }

    // ------------------------------------------------------------------ benchmarks
    static void benchmarks(Scanner in) {
        while (true) {
            System.out.println();
            System.out.println("--- Benchmarks ---");
            System.out.println("1) Run stress test now (200 seats, 1000 attempts, 64 threads)");
            System.out.println("2) Show saved runs");
            System.out.println("3) Compare strategies (averages over all saved runs)");
            System.out.println("4) Export saved runs to benchmark_results.csv");
            System.out.println("0) Back");
            String c = ask(in, "> ");
            if (c == null || c.equals("0")) return;
            try {
                switch (c) {
                    case "1" -> {
                        Concepts.note("Thread pool + CountDownLatch", "64 worker threads (ExecutorService) wait on a CountDownLatch and start together = maximum contention.");
                        StressTest.printAll(200, 1000, 64);
                    }
                    case "2" -> System.out.println("\n" + Store.runsTable(30));
                    case "3" -> System.out.println("\n" + Store.compareTable());
                    case "4" -> System.out.println("Exported " + Store.exportCsv(Path.of("benchmark_results.csv")) + " runs to benchmark_results.csv");
                    default -> System.out.println("Unknown option.");
                }
            } catch (Exception e) { report(e); }
        }
    }
}
