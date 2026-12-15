/**
 * Prints which Operating System / Java / Database concept the program is using at each step,
 * e.g.  [CONCEPT: Deadlock prevention] ...
 * Turn the messages on or off from the main menu.
 */
final class Concepts {
    static volatile boolean on = true;

    /** Prints one concept message (only when concept messages are ON). */
    static void note(String concept, String explanation) {
        if (on) System.out.println("  [CONCEPT: " + concept + "] " + explanation);
    }

    static void forDbStrategy(DbStrategy s) {
        switch (s) {
            case DB_PESSIMISTIC -> note("Pessimistic locking / Mutual exclusion",
                    "SELECT ... FOR UPDATE locks each seat row. Any other thread that wants the same seat must WAIT until we commit.");
            case DB_OPTIMISTIC -> note("Optimistic locking (version check)",
                    "No lock while reading. UPDATE ... WHERE version=? succeeds only if nobody changed the seat in between.");
            case DB_NO_LOCK -> note("Race condition (no locking)",
                    "No protection at all - only the database UNIQUE constraint stops a double booking.");
        }
    }

    static void forLabStrategy(Strategy s) {
        switch (s) {
            case UNSAFE -> note("Race condition (check-then-act)",
                    "Threads check 'is the seat free?' and then book it with no lock, so two threads can both win = double booking.");
            case GLOBAL_LOCK -> note("Mutual exclusion - synchronized (one global lock)",
                    "Only one thread can book at a time. Correct, but every thread waits in a single line.");
            case PER_SEAT_LOCK -> note("Mutual exclusion - ReentrantLock per seat (fine-grained locking)",
                    "Each seat has its own lock: threads fighting for the SAME seat wait, different seats book in parallel.");
            case CAS -> note("Lock-free programming - Compare-And-Swap (AtomicReference)",
                    "compareAndSet(null, user) claims the seat in one atomic CPU step; the loser simply gets 'false'.");
        }
    }

    /** The full list, shown from the menus. */
    static void printAll() {
        String[][] list = {
            { "Multithreading", "Bot simulation (one Thread per bot), stress test and lab use many threads at the same time.",
              "Bots.java, StressTest.java, Lab.java" },
            { "Thread pool", "ExecutorService runs many booking tasks on a fixed number of worker threads.",
              "Lab.fire, StressTest, DeadlockDemo" },
            { "Race condition", "UNSAFE / DB_NO_LOCK check-then-act: two threads both see a seat free and both book it.",
              "BookingService UNSAFE, Lab menu 4" },
            { "Critical section / Mutual exclusion", "Only one thread at a time may change a seat: synchronized, ReentrantLock, row lock.",
              "BookingService, Store.acquire" },
            { "Lock-free CAS", "AtomicReference.compareAndSet claims a seat without any lock.", "BookingService CAS" },
            { "Pessimistic locking", "SELECT ... FOR UPDATE locks the seat row until commit (default for customers).", "Store.acquire" },
            { "Optimistic locking", "UPDATE ... WHERE version=? - retry/fail if someone else changed the row.", "Store.acquire" },
            { "Deadlock", "Alice locks seat 1 then wants 2, Bob locks 2 then wants 1 -> circular wait, nobody continues.",
              "Admin menu 4 (DeadlockDemo)" },
            { "Deadlock prevention (resource ordering)", "Seats are ALWAYS locked in sorted seat-id order, so circular wait is impossible.",
              "Store.hold / Store.pay, multi-seat booking" },
            { "Atomic transaction (ACID, all-or-nothing)", "Booking C5 C6 C7: all seats are booked or none (commit / rollback).",
              "Db.tx, Store.hold" },
            { "Database constraint as safety net", "UNIQUE(active_key) makes a double booking impossible even if Java code is wrong.",
              "Db schema, benchmark BLOCKED column" },
            { "Timeout / lease", "A held seat is released automatically after 2 minutes if you don't pay.", "Store.HOLD_MS" },
            { "Background daemon thread + scheduler", "'hold-reaper' (ScheduledExecutorService) checks every 5 s for expired holds.",
              "Store.startReaper" },
            { "Producer-consumer / Bounded buffer", "Connection pool is a BlockingQueue: threads wait when all 8 connections are in use.",
              "Db.take / Db.give" },
            { "FIFO queue (waiting list)", "When a seat is freed it goes to the first person who joined its waiting list.",
              "Store.promote" },
            { "wait / notify (thread signalling)", "Bots pause with pauseLock.wait() and resume with notifyAll().", "Bots.java" },
            { "volatile + Atomic counters", "volatile flags stop/pause threads; AtomicInteger counts without locks.", "Bots.java, Store" },
            { "Synchronizers", "CountDownLatch starts all threads at the same moment; CyclicBarrier lines up the deadlock demo.",
              "StressTest, Lab, DeadlockDemo" },
            { "Password hashing (security)", "Passwords stored as PBKDF2 + random salt, never as plain text.", "Store.register / login" },
        };
        System.out.println();
        System.out.println("=============== CONCEPTS USED IN THIS PROJECT ===============");
        int i = 1;
        for (String[] c : list) {
            System.out.printf("%2d. %s%n    %s%n    Where: %s%n", i++, c[0], c[1], c[2]);
        }
        System.out.println("=============================================================");
        System.out.println("Concept messages while you use the app are " + (on ? "ON" : "OFF") + " (main menu 6 to switch).");
    }
}
