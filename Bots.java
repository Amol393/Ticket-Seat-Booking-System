import java.sql.SQLException;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/** Live simulation: N bot customers keep booking and cancelling on their own threads. Supports pause / resume / stop. */
final class Bots {
    private static final DateTimeFormatter T = DateTimeFormatter.ofPattern("HH:mm:ss");
    private final List<Thread> threads = new ArrayList<>();
    private final Object pauseLock = new Object();
    private volatile boolean running, paused;
    final AtomicInteger booked = new AtomicInteger(), lost = new AtomicInteger(), cancelled = new AtomicInteger();

    boolean isRunning() { return running; }
    boolean isPaused() { return paused; }

    void start(int n) throws SQLException {
        List<Store.Event> evs = Store.events();
        if (evs.isEmpty()) throw new IllegalStateException("no shows exist");
        evs = evs.subList(0, Math.min(3, evs.size()));   // bots crowd into the first 3 shows so they really compete for seats
        final List<Store.Event> target = evs;
        running = true; paused = false;
        for (int i = 1; i <= n; i++) {
            Store.User u = Store.botUser("bot" + i);
            Thread t = new Thread(() -> loop(u, target), "bot-" + i);
            threads.add(t);
            t.start();
        }
    }

    void pause() { paused = true; }

    void resume() { synchronized (pauseLock) { paused = false; pauseLock.notifyAll(); } }

    void stop() {
        running = false;
        resume();
        for (Thread t : threads) t.interrupt();
        for (Thread t : threads) try { t.join(3000); } catch (InterruptedException ignored) { }
        threads.clear();
    }

    private void log(String msg) {
        System.out.println("[" + LocalTime.now().format(T) + "] " + Thread.currentThread().getName() + " " + msg);
    }

    private void loop(Store.User u, List<Store.Event> evs) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        while (running) {
            try {
                synchronized (pauseLock) { while (paused && running) pauseLock.wait(); }
                Thread.sleep(200 + rnd.nextInt(500));
                if (!running) break;
                if (rnd.nextInt(10) < 3 && cancelOne(u)) continue;
                bookOne(u, evs.get(rnd.nextInt(evs.size())), rnd);
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                log("database busy: " + e.getMessage().split("\n")[0]);
            }
        }
    }

    private boolean cancelOne(Store.User u) throws SQLException {
        List<String> codes = Store.activeCodes(u.id());
        if (codes.isEmpty()) return false;
        String code = codes.get(ThreadLocalRandom.current().nextInt(codes.size()));
        List<String> notes = new ArrayList<>();
        Store.cancel(u.id(), code, notes);
        cancelled.incrementAndGet();
        log("cancelled ticket " + code + " (" + u.name() + ")");
        for (String n : notes) log("-> " + n);
        return true;
    }

    private void bookOne(Store.User u, Store.Event ev, Random rnd) throws SQLException {
        List<Store.Seat> seats = Store.seats(ev.id());
        // 60% of the time fight over the first few seats, so the bots collide often
        Store.Seat s = seats.get(rnd.nextInt(rnd.nextInt(10) < 6 ? Math.min(10, seats.size()) : seats.size()));
        if (!s.status().equals("FREE")) { lost.incrementAndGet(); log("wanted " + s.label() + " but it is " + s.status() + " (" + u.name() + ")"); return; }
        Store.Result r = Store.hold(u.id(), ev.id(), List.of(s.id()));
        if (!r.ok()) { lost.incrementAndGet(); log("lost the race for " + s.label() + " in \"" + ev.title() + "\" (" + u.name() + ")"); return; }
        Store.work();
        List<String> codes = Store.pay(u.id(), List.of(s.id()));
        if (codes == null) { log("hold on " + s.label() + " expired before payment"); return; }
        booked.incrementAndGet();
        log("booked " + s.label() + " for \"" + ev.title() + "\" at " + ev.theatre() + " Rs." + s.price() + " (" + u.name() + ", ticket " + codes.get(0) + ")");
    }
}
