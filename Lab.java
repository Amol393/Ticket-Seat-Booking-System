import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** The original in-memory concurrency lab (4 strategies), now a sub-menu of the application. */
final class Lab {
    static final int ROWS = 10, COLS = 10;
    static final BookingService service = new BookingService(ROWS * COLS);
    static Strategy strategy = Strategy.PER_SEAT_LOCK;
    static int users = 30;
    static final int POOL = 16;

    record Outcome(boolean ok, String thread) {}

    static void menu(Scanner in) throws Exception {
        System.out.println("=== Concurrency Lab (in-memory) ===");
        while (true) {
            printMenu();
            System.out.print("> ");
            if (!in.hasNextLine()) return;
            String c = in.nextLine().trim();
            try {
                switch (c) {
                    case "1" -> chooseStrategy(in);
                    case "2" -> setUsers(in);
                    case "3" -> bookOne(in);
                    case "4" -> raceForOneSeat(in);
                    case "5" -> everyoneBooks();
                    case "6" -> printMap();
                    case "7" -> { service.reset(); System.out.println("All seats are free again."); }
                    case "8" -> StressTest.printAll(200, 1000, 64);
                    case "0", "q" -> { return; }
                    default -> System.out.println("Unknown option.");
                }
            } catch (Exception e) {
                System.out.println("Error: " + e.getMessage());
            }
        }
    }

    static void printMenu() {
        System.out.println();
        System.out.println("Strategy: " + strategy + "   Concurrent users: " + users);
        System.out.println("1) Choose locking strategy");
        System.out.println("2) Set number of concurrent users");
        System.out.println("3) Book one seat");
        System.out.println("4) Race for one seat");
        System.out.println("5) Everyone books random seats at once");
        System.out.println("6) Show seat map");
        System.out.println("7) Reset seats");
        System.out.println("8) Stress test (all strategies incl. database)");
        System.out.println("0) Back");
    }

    static void chooseStrategy(Scanner in) {
        Strategy[] all = Strategy.values();
        String[] info = {
            "No protection. Two threads can both see a seat as free.",
            "One lock for the whole system. Correct, but everyone waits in line.",
            "One lock per seat. Correct, and different seats book in parallel.",
            "No locks. A seat is claimed with an atomic compare-and-set." };
        for (int i = 0; i < all.length; i++) System.out.printf("  %d) %-14s %s%n", i + 1, all[i], info[i]);
        System.out.print("Pick 1-" + all.length + ": ");
        int k = Integer.parseInt(in.nextLine().trim());
        strategy = all[k - 1];
        System.out.println("Strategy set to " + strategy);
        Concepts.forLabStrategy(strategy);
    }

    static void setUsers(Scanner in) {
        System.out.print("Concurrent users (5-200): ");
        int n = Integer.parseInt(in.nextLine().trim());
        if (n < 5 || n > 200) throw new IllegalArgumentException("must be between 5 and 200");
        users = n;
    }

    static void bookOne(Scanner in) {
        System.out.print("Seat (e.g. B7): ");
        int id = parseSeat(in.nextLine());
        boolean ok = service.book(strategy, id, "you");
        System.out.println("Seat " + name(id) + ": " + (ok ? "booked" : "already taken"));
    }

    static void raceForOneSeat(Scanner in) throws Exception {
        System.out.print("Seat to fight over (blank = random free seat): ");
        String s = in.nextLine().trim();
        int id = s.isEmpty() ? randomFreeSeat() : parseSeat(s);
        if (id < 0) { System.out.println("No free seats left. Reset first."); return; }
        final int seat = id;
        Concepts.forLabStrategy(strategy);
        Concepts.note("Thread pool + CountDownLatch", users + " tasks on " + POOL + " worker threads are released at the same moment.");
        List<Outcome> rs = fire(k -> seat, users);
        long ok = rs.stream().filter(Outcome::ok).count();
        long th = rs.stream().map(Outcome::thread).distinct().count();
        System.out.println(users + " users raced for seat " + name(seat) + ": " + ok + " got it across " + th + " worker threads. "
                + (ok > 1 ? "DOUBLE BOOKING!" : ok == 1 ? "Exactly one winner." : "Seat was already taken."));
        System.out.println("Double bookings so far: " + service.doubleBookings());
    }

    static void everyoneBooks() throws Exception {
        Concepts.forLabStrategy(strategy);
        long t0 = System.nanoTime();
        List<Outcome> rs = fire(k -> ThreadLocalRandom.current().nextInt(service.size()), users);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        long ok = rs.stream().filter(Outcome::ok).count();
        long th = rs.stream().map(Outcome::thread).distinct().count();
        System.out.println(users + " users booked random seats in " + ms + " ms using " + th + " worker threads: " + ok + " bookings accepted.");
        int d = service.doubleBookings();
        System.out.println(d > 0 ? d + " seat(s) are now DOUBLE BOOKED." : "No double bookings.");
        printMap();
    }

    /** Runs n booking attempts on a worker pool, all released at the same moment. */
    static List<Outcome> fire(java.util.function.IntUnaryOperator seatFor, int n) throws Exception {
        AtomicInteger counter = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(POOL, r -> new Thread(r, "worker-" + counter.incrementAndGet()));
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Outcome>> fs = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            final int u = k;
            fs.add(pool.submit(() -> {
                start.await();
                boolean ok = service.book(strategy, seatFor.applyAsInt(u), "u" + u);
                return new Outcome(ok, Thread.currentThread().getName());
            }));
        }
        start.countDown();
        List<Outcome> out = new ArrayList<>();
        for (Future<Outcome> f : fs) out.add(f.get());
        pool.shutdown();
        return out;
    }

    static void printMap() {
        System.out.println();
        System.out.println("            [ STAGE ]");
        System.out.print("    ");
        for (int c = 1; c <= COLS; c++) System.out.printf("%-3d", c);
        System.out.println();
        for (int r = 0; r < ROWS; r++) {
            System.out.print((char) ('A' + r) + "   ");
            for (int c = 0; c < COLS; c++) System.out.print(service.ownerOf(r * COLS + c) == null ? ".  " : "X  ");
            System.out.println();
        }
        System.out.println(". = free, X = booked");
        System.out.println("Booked: " + service.bookedSeats() + "  Free: " + (service.size() - service.bookedSeats())
                + "  Double bookings: " + service.doubleBookings());
    }

    static int randomFreeSeat() {
        List<Integer> free = new ArrayList<>();
        for (int i = 0; i < service.size(); i++) if (service.ownerOf(i) == null) free.add(i);
        return free.isEmpty() ? -1 : free.get(ThreadLocalRandom.current().nextInt(free.size()));
    }

    static String name(int i) { return "" + (char) ('A' + i / COLS) + (i % COLS + 1); }

    static int parseSeat(String s) {
        s = s.trim().toUpperCase();
        if (s.length() < 2) throw new IllegalArgumentException("use a format like B7");
        int r = s.charAt(0) - 'A', c = Integer.parseInt(s.substring(1)) - 1;
        if (r < 0 || r >= ROWS || c < 0 || c >= COLS) throw new IllegalArgumentException("seat out of range (A1-J10)");
        return r * COLS + c;
    }
}
