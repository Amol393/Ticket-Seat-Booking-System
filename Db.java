import java.sql.*;
import java.util.concurrent.*;

/**
 * Database connection + a small connection pool (BlockingQueue).
 * Default: the built-in H2 database in ./data/ (no setup, works in VS Code straight away).
 * Set use_mysql=true in db.properties (with url, user, password) to save everything in MySQL instead,
 * so you can query it in MySQL Workbench.
 */
final class Db {
    static final String H2_URL = "jdbc:h2:./data/ticketlab;LOCK_TIMEOUT=5000";
    static String URL = H2_URL, USER = "", PASSWORD = "";
    static boolean mysql = false;
    static final int POOL_SIZE = 8;
    private static final BlockingQueue<Connection> pool = new ArrayBlockingQueue<>(POOL_SIZE);

    interface Tx<T> { T run(Connection c) throws SQLException; }

    private static final String[] SCHEMA = {
        "CREATE TABLE IF NOT EXISTS users(id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(40) UNIQUE NOT NULL, "
            + "salt VARCHAR(40) NOT NULL, password_hash VARCHAR(80) NOT NULL, role VARCHAR(10) NOT NULL)",
        "CREATE TABLE IF NOT EXISTS theatres(id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(60) NOT NULL, city VARCHAR(40) NOT NULL)",
        "CREATE TABLE IF NOT EXISTS events(id BIGINT AUTO_INCREMENT PRIMARY KEY, title VARCHAR(80) NOT NULL, "
            + "show_time VARCHAR(30) NOT NULL, benchmark BOOLEAN DEFAULT FALSE NOT NULL, theatre_id BIGINT)",
        "CREATE TABLE IF NOT EXISTS seats(id BIGINT AUTO_INCREMENT PRIMARY KEY, event_id BIGINT NOT NULL, "
            + "row_label CHAR(1) NOT NULL, num INT NOT NULL, category VARCHAR(10) NOT NULL, price INT NOT NULL, "
            + "status VARCHAR(8) DEFAULT 'FREE' NOT NULL, held_by BIGINT, hold_until BIGINT, version INT DEFAULT 0 NOT NULL, "
            + "UNIQUE(event_id, row_label, num), FOREIGN KEY(event_id) REFERENCES events(id))",
        // active_key = seat id while the booking is ACTIVE, NULL once cancelled.
        // UNIQUE(active_key) is the database's last line of defence: it makes a double booking impossible.
        "CREATE TABLE IF NOT EXISTS bookings(id BIGINT AUTO_INCREMENT PRIMARY KEY, ticket_code VARCHAR(12) UNIQUE NOT NULL, "
            + "user_id BIGINT NOT NULL, event_id BIGINT NOT NULL, seat_id BIGINT NOT NULL, price INT NOT NULL, "
            + "booked_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL, status VARCHAR(10) NOT NULL, "
            + "source VARCHAR(10) NOT NULL, active_key BIGINT UNIQUE)",
        "CREATE TABLE IF NOT EXISTS waiting_list(id BIGINT AUTO_INCREMENT PRIMARY KEY, event_id BIGINT NOT NULL, "
            + "seat_id BIGINT NOT NULL, user_id BIGINT NOT NULL, requested_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL)",
        "CREATE TABLE IF NOT EXISTS audit_log(id BIGINT AUTO_INCREMENT PRIMARY KEY, ts TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL, "
            + "thread_name VARCHAR(40), action VARCHAR(30), seat_id BIGINT, detail VARCHAR(200))",
        "CREATE TABLE IF NOT EXISTS benchmark_runs(id BIGINT AUTO_INCREMENT PRIMARY KEY, run_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL, "
            + "strategy VARCHAR(20), seats INT, attempts INT, threads INT, successes INT, seats_booked INT, doubles INT, "
            + "blocked INT, time_ms BIGINT)"
    };

    /** Easy-to-query views for MySQL Workbench (SELECT * FROM booking_details ...). */
    private static final String[] VIEWS = {
        "CREATE OR REPLACE VIEW booking_details AS SELECT b.ticket_code, u.name AS customer, t.name AS theatre, t.city, "
            + "e.title AS movie, e.show_time, CONCAT(s.row_label, s.num) AS seat, s.category, b.price, b.status, b.source, b.booked_at "
            + "FROM bookings b JOIN users u ON u.id = b.user_id JOIN events e ON e.id = b.event_id "
            + "JOIN seats s ON s.id = b.seat_id LEFT JOIN theatres t ON t.id = e.theatre_id WHERE e.benchmark = FALSE",
        "CREATE OR REPLACE VIEW show_occupancy AS SELECT e.id AS show_id, t.name AS theatre, t.city, e.title AS movie, e.show_time, "
            + "COUNT(*) AS total_seats, SUM(CASE WHEN s.status = 'BOOKED' THEN 1 ELSE 0 END) AS booked_seats, "
            + "SUM(CASE WHEN s.status = 'FREE' THEN 1 ELSE 0 END) AS free_seats FROM events e JOIN seats s ON s.event_id = e.id "
            + "LEFT JOIN theatres t ON t.id = e.theatre_id WHERE e.benchmark = FALSE GROUP BY e.id, t.name, t.city, e.title, e.show_time"
    };

    /** Reads db.properties (if present) to decide which database to use. */
    private static void loadConfig() {
        java.nio.file.Path p = java.nio.file.Path.of("db.properties");
        if (!java.nio.file.Files.exists(p)) return;
        java.util.Properties pr = new java.util.Properties();
        try (var r = java.nio.file.Files.newBufferedReader(p)) { pr.load(r); }
        catch (java.io.IOException e) { throw new IllegalStateException("cannot read db.properties: " + e.getMessage()); }
        if (!pr.getProperty("use_mysql", "false").trim().equalsIgnoreCase("true")) return;   // keep the built-in H2 database
        URL = pr.getProperty("url", H2_URL).trim();
        USER = pr.getProperty("user", "").trim();
        PASSWORD = pr.getProperty("password", "").trim();
    }

    private static Connection open() throws SQLException {
        Connection c = DriverManager.getConnection(URL, USER, PASSWORD);
        if (mysql) {
            // READ COMMITTED: InnoDB then locks only the rows we really touch; lock waits give up after 5 s (like H2's LOCK_TIMEOUT)
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            try (Statement st = c.createStatement()) { st.execute("SET SESSION innodb_lock_wait_timeout = 5"); }
        }
        return c;
    }

    static void init() throws SQLException {
        loadConfig();
        mysql = URL.startsWith("jdbc:mysql");
        if (System.getProperty("test.url") != null) URL = System.getProperty("test.url");   // used only for testing
        System.out.println("Database: " + (mysql ? "MySQL  " + URL.replaceAll("\\?.*", "") + "  (open it in MySQL Workbench)"
                : "built-in H2 in ./data/  (set use_mysql=true in db.properties to use MySQL)"));
        try {
            for (int i = 0; i < POOL_SIZE; i++) pool.add(open());
        } catch (SQLException e) {
            if (mysql && e.getMessage() != null && e.getMessage().contains("No suitable driver"))
                throw new SQLException("MySQL driver not found. Put mysql-connector-j-*.jar into the lib folder.", e);
            if (mysql) throw new SQLException("Cannot connect to MySQL: " + e.getMessage()
                    + "\n  Check that the MySQL80 service is running and that user/password in db.properties are correct.", e);
            throw e;
        }
        tx(c -> {
            try (Statement st = c.createStatement()) {
                for (String s : SCHEMA) st.execute(s);
                if (!mysql) st.execute("ALTER TABLE events ADD COLUMN IF NOT EXISTS theatre_id BIGINT"); // upgrades an old H2 database
                for (String v : VIEWS) st.execute(v);
            }
            return null;
        });
        if (scalarOnce("SELECT COUNT(*) FROM users") == 0) seedUsers();
        if (scalarOnce("SELECT COUNT(*) FROM theatres") == 0) seedTheatres();
    }

    static boolean isDuplicate(SQLException e) { return e.getErrorCode() == 23505 || e.getErrorCode() == 1062; }   // H2 / MySQL
    static boolean isDeadlock(SQLException e) { return e.getErrorCode() == 40001 || e.getErrorCode() == 1213; }
    static boolean isLockTimeout(SQLException e) { return e.getErrorCode() == 50200 || e.getErrorCode() == 1205; }

    private static long scalarOnce(String sql) throws SQLException { return tx(c -> scalar(c, sql)); }

    private static void seedUsers() throws SQLException {
        Store.register("admin", "admin123", "ADMIN");
        Store.register("alice", "alice123", "CUSTOMER");
    }

    static final int THEATRES = 10, MOVIES_PER_THEATRE = 10, SEAT_ROWS = 10, SEATS_PER_ROW = 10;   // 10 x 10 = 100 seats per show

    private static final String[] THEATRE_NAMES = { "Galaxy Cinemas", "Star Talkies", "Royal Multiplex", "Sapphire Screens",
            "Lotus Picture House", "Silver Screen Plaza", "Moonlight Theatre", "Orchid Cineplex", "Sunrise Cinemas", "Peacock Theatre" };
    private static final String[] CITIES = { "Mumbai", "Delhi", "Bengaluru", "Hyderabad", "Chennai", "Kolkata", "Pune", "Ahmedabad",
            "Jaipur", "Lucknow", "Kochi", "Chandigarh", "Indore", "Bhopal", "Nagpur", "Surat", "Visakhapatnam", "Coimbatore", "Patna",
            "Guwahati", "Mysuru", "Varanasi", "Bhubaneswar", "Thiruvananthapuram", "Dehradun", "Madurai", "Vadodara", "Ranchi" };
    private static final String[] MOVIES = { "Monsoon Express", "The Lost Temple", "Midnight in the City", "Desert Storm",
            "Chai and Chaos", "The Cricket Dream", "Ghosts of the Ghats", "Skyward", "Silent Valley", "Kingdom of Sand" };
    private static final String[] SLOTS = { "10:00", "13:30", "17:00", "20:30" };

    /** 10 theatres, each in a random Indian city (picked once, then stored), each showing 10 movies with 100 seats. */
    private static void seedTheatres() throws SQLException {
        System.out.println("First run: creating " + THEATRES + " theatres x " + MOVIES_PER_THEATRE + " movies x "
                + SEAT_ROWS * SEATS_PER_ROW + " seats...");
        java.util.Random rnd = new java.util.Random();
        java.util.List<String> cities = new java.util.ArrayList<>(java.util.List.of(CITIES));
        java.util.Collections.shuffle(cities, rnd);
        java.time.LocalDate d = java.time.LocalDate.now();
        for (int t = 0; t < THEATRES; t++) {
            long tid = Store.createTheatre(THEATRE_NAMES[t], cities.get(t));
            java.util.List<String> movies = new java.util.ArrayList<>(java.util.List.of(MOVIES));
            java.util.Collections.shuffle(movies, rnd);
            for (int m = 0; m < MOVIES_PER_THEATRE; m++)
                Store.createEvent(tid, movies.get(m), d.plusDays(1 + m / SLOTS.length) + " " + SLOTS[m % SLOTS.length],
                        SEAT_ROWS, SEATS_PER_ROW, false);
        }
    }

    static Connection take() throws SQLException {
        try {
            Connection c = pool.poll(30, TimeUnit.SECONDS);
            if (c == null) throw new SQLException("No free database connection (pool exhausted)");
            return c;
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new SQLException("interrupted"); }
    }

    static void give(Connection c) {
        try { if (!c.getAutoCommit()) c.rollback(); c.setAutoCommit(true); } catch (SQLException ignored) { }
        pool.offer(c);
    }

    /** Runs body in one transaction. Commits at the end, rolls back on any exception. */
    static <T> T tx(Tx<T> body) throws SQLException {
        Connection c = take();
        try {
            c.setAutoCommit(false);
            T r = body.run(c);
            c.commit();
            return r;
        } catch (SQLException | RuntimeException e) {
            try { c.rollback(); } catch (SQLException ignored) { }
            throw e;
        } finally { give(c); }
    }

    static PreparedStatement prep(Connection c, String sql, Object... a) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        for (int i = 0; i < a.length; i++) ps.setObject(i + 1, a[i]);
        return ps;
    }

    static int update(Connection c, String sql, Object... a) throws SQLException {
        try (PreparedStatement ps = prep(c, sql, a)) { return ps.executeUpdate(); }
    }

    /** First column of the first row as long, or -1 when there is no row. */
    static long scalar(Connection c, String sql, Object... a) throws SQLException {
        try (PreparedStatement ps = prep(c, sql, a); ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : -1; }
    }
}
