import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

enum Strategy { UNSAFE, GLOBAL_LOCK, PER_SEAT_LOCK, CAS }

class Seat {
    final AtomicReference<String> owner = new AtomicReference<>();
    final ReentrantLock lock = new ReentrantLock();
    final AtomicInteger grants = new AtomicInteger(); // how many times this seat was "successfully" booked
}

/** Core of the project: the same booking logic implemented with 4 concurrency strategies. */
class BookingService {
    private final Seat[] seats;
    private final Object globalLock = new Object();

    BookingService(int n) {
        seats = new Seat[n];
        reset();
    }

    void reset() {
        for (int i = 0; i < seats.length; i++) seats[i] = new Seat();
    }

    /** Simulates payment/validation work (1 ms) so race windows and lock costs are visible. */
    private static void work() {
        try { Thread.sleep(1); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    boolean book(Strategy s, int id, String user) {
        Seat st = seats[id];
        switch (s) {
            case UNSAFE: // check-then-act with no protection: RACE CONDITION
                if (st.owner.get() == null) {
                    work();
                    st.owner.set(user);
                    st.grants.incrementAndGet();
                    return true;
                }
                return false;
            case GLOBAL_LOCK: // correct, but every booking waits for every other booking
                synchronized (globalLock) { return take(st, user); }
            case PER_SEAT_LOCK: // correct, only threads fighting for the same seat wait
                st.lock.lock();
                try { return take(st, user); } finally { st.lock.unlock(); }
            case CAS: // lock-free: do work, then atomically claim the seat if still free
                if (st.owner.get() != null) return false;
                work();
                if (st.owner.compareAndSet(null, user)) { st.grants.incrementAndGet(); return true; }
                return false;
        }
        return false;
    }

    private boolean take(Seat st, String user) {
        if (st.owner.get() != null) return false;
        work();
        st.owner.set(user);
        st.grants.incrementAndGet();
        return true;
    }

    int bookedSeats() {
        int c = 0;
        for (Seat s : seats) if (s.owner.get() != null) c++;
        return c;
    }

    /** A seat granted more than once = double booking (the bug we want to expose). */
    int doubleBookings() {
        int c = 0;
        for (Seat s : seats) c += Math.max(0, s.grants.get() - 1);
        return c;
    }

    int size() { return seats.length; }

    /** Current owner of a seat, or null if free. */
    String ownerOf(int id) { return seats[id].owner.get(); }
}
