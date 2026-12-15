import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

/** Two customers book the same two seats in opposite order. Unsorted locking deadlocks; sorted locking does not. */
final class DeadlockDemo {
    static void run(boolean sortedLocks) throws Exception {
        long ev = Store.createEvent("deadlock demo", "-", 1, 2, true);
        try {
            List<Long> ids = Store.seatIds(ev);
            long a = ids.get(0), b = ids.get(1);
            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService ex = Executors.newFixedThreadPool(2);
            Future<String> f1 = ex.submit(() -> attempt("Alice", 1, List.of(a, b), sortedLocks, barrier));
            Future<String> f2 = ex.submit(() -> attempt("Bob", 2, List.of(b, a), sortedLocks, barrier));
            System.out.println("Alice wants seats [1,2], Bob wants seats [2,1]. Lock order: "
                    + (sortedLocks ? "SORTED by seat id (the fix)" : "AS REQUESTED (risky)"));
            System.out.println("  Alice -> " + f1.get());
            System.out.println("  Bob   -> " + f2.get());
            ex.shutdown();
        } finally { Store.deleteEvent(ev); }
    }

    private static String attempt(String who, long uid, List<Long> order, boolean sorted, CyclicBarrier bar) {
        List<Long> o = sorted ? order.stream().sorted().toList() : order;
        try {
            Db.tx(c -> {
                for (int i = 0; i < o.size(); i++) {
                    Store.acquire(c, DbStrategy.DB_PESSIMISTIC, o.get(i), uid, Store.now() + 60_000, "HELD");
                    if (i == 0) try { bar.await(1500, TimeUnit.MILLISECONDS); } catch (Exception ignored) { } // make both hold their first lock
                }
                c.rollback(); // demo only: do not keep the seats
                return null;
            });
            return "OK, got both seats";
        } catch (SQLException e) {
            if (Db.isDeadlock(e)) return "DEADLOCK detected by the database, transaction rolled back";
            if (Db.isLockTimeout(e)) return "LOCK TIMEOUT";
            return "error: " + e.getMessage();
        }
    }
}
