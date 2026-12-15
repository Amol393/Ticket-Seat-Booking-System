import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class StressTest {
    record Result(String strategy, int attempts, int successes, int seatsBooked, int doubleBookings, int blocked, long ms) {}

    /** In-memory strategies (BookingService). */
    static Result run(Strategy s, int seats, int attempts, int threads) throws InterruptedException {
        BookingService svc = new BookingService(seats);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1), done = new CountDownLatch(attempts);
        AtomicInteger ok = new AtomicInteger();
        for (int i = 0; i < attempts; i++) {
            final int u = i;
            pool.submit(() -> {
                try {
                    start.await(); // all threads released together = maximum contention
                    int seat = ThreadLocalRandom.current().nextInt(seats);
                    if (svc.book(s, seat, "u" + u)) ok.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally { done.countDown(); }
            });
        }
        long t0 = System.nanoTime();
        start.countDown();
        done.await();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        pool.shutdown();
        return new Result(s.name(), attempts, ok.get(), svc.bookedSeats(), svc.doubleBookings(), 0, ms);
    }

    /** Database strategies: same experiment, but every booking is a real SQL transaction. */
    static Result runDb(DbStrategy s, int seats, int attempts, int threads) throws Exception {
        long ev = Store.createEvent("benchmark", "-", (seats + 9) / 10, 10, true);
        try {
            List<Long> ids = Store.seatIds(ev);
            Store.constraintBlocks.set(0);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1), done = new CountDownLatch(attempts);
            AtomicInteger ok = new AtomicInteger();
            for (int i = 0; i < attempts; i++) {
                final int u = i + 1;
                pool.submit(() -> {
                    try {
                        start.await();
                        long seat = ids.get(ThreadLocalRandom.current().nextInt(ids.size()));
                        if (Store.bookNow(s, u, seat)) ok.incrementAndGet();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally { done.countDown(); }
                });
            }
            long t0 = System.nanoTime();
            start.countDown();
            done.await();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            pool.shutdown();
            return new Result(s.name(), attempts, ok.get(), Store.countBooked(ev), Store.doubleBookedSeats(ev), Store.constraintBlocks.get(), ms);
        } finally { Store.deleteEvent(ev); }
    }

    static void printAll(int seats, int attempts, int threads) throws Exception {
        System.out.printf("seats=%d attempts=%d threads=%d (database pool = %d connections)%n", seats, attempts, threads, Db.POOL_SIZE);
        System.out.printf("%-15s %9s %10s %7s %7s %7s%n", "STRATEGY", "SUCCESSES", "SEATS_USED", "DOUBLES", "BLOCKED", "TIME_MS");
        List<Result> all = new ArrayList<>();
        for (Strategy s : Strategy.values()) all.add(run(s, seats, attempts, threads));
        for (DbStrategy s : DbStrategy.values()) all.add(runDb(s, seats, attempts, threads));
        for (Result r : all) {
            System.out.printf("%-15s %9d %10d %7d %7d %7d%n", r.strategy(), r.successes(), r.seatsBooked(), r.doubleBookings(), r.blocked(), r.ms());
            Store.saveRun(r.strategy(), seats, attempts, threads, r.successes(), r.seatsBooked(), r.doubleBookings(), r.blocked(), r.ms());
        }
        System.out.println("DOUBLES = seats granted more than once.  BLOCKED = double bookings refused by the database UNIQUE constraint.");
        System.out.println("(results saved to the benchmark_runs table)");
    }
}
