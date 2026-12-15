# Ticket Booking System - Multithreading + Database (Java 17+, terminal)

Run (Windows):  run.bat        Run (Linux/Mac):  ./run.sh        Benchmark only:  run.bat stress
Needs only a JDK 17+. The database (H2, embedded) is the single jar in lib/, no install needed.
Data is stored in ./data/ (created on first run, delete the folder to reset). Run one instance at a time.
IMPORTANT if you ran an older version: delete the ./data/ folder once, so the 10 theatres and their movies are created fresh.

Demo accounts: admin / admin123   alice / alice123   (or register your own)

## Database: built-in H2 (default) or MySQL (for MySQL Workbench)
Default: use_mysql=false in db.properties -> built-in H2 database in ./data/, nothing to install, runs straight from VS Code.
MySQL:   1) download MySQL Connector/J (Platform Independent .zip) from dev.mysql.com/downloads/connector/j/ and copy
            mysql-connector-j-x.y.z.jar into the lib folder
         2) in db.properties set use_mysql=true and password=<your MySQL root password>
         3) run.bat -> it prints "Database: MySQL ..." and creates the database `ticketbooking` with all tables
         4) in MySQL Workbench: refresh Schemas, open sql/workbench_queries.sql, run queries (Ctrl+Enter)
Views for easy queries: booking_details (every booking with customer/theatre/city/movie/seat) and show_occupancy.
Switch back to H2 any time with use_mysql=false (the two databases keep separate data).

## Theatres, movies and seat booking (new)
- Login with username + password, then "Welcome, <name>!".
- 10 theatres, each in a random city in India (cities are picked randomly on the first run and then saved).
- Choosing a theatre lists its 10 movies:  Movie 1) ... Movie 10)  with show time and free seats.
- Each movie has 100 seats (rows A-J x seats 1-10). Customer menu 2 "Book a seat": theatre -> movie -> seat map -> type a seat (e.g. C5).
  If the seat is free it is booked; if it is already taken you get "Sorry, seat C5 is already booked. Please choose another seat."
- Customer menu 3 is the older "book by category" flow (prices, quantity, auto-pick). Admin: 2 = add a movie to a theatre, 10 = add a theatre.
- Admin dashboard shows occupancy per theatre and the busiest shows.

## The 10 features
1. Login and roles      - register/login (PBKDF2 password hashing), CUSTOMER and ADMIN menus
2. Multiple shows       - 10 theatres x 10 movies, each show has its own 100-seat map; admin can add more
3. Categories + pricing - FRONT ROW Rs.1000 (row A) / VIP Rs.500 (B-C) / REGULAR Rs.300 (D-E) / ECONOMY Rs.150 (F+).
                         Customer picks a category (prices + free seats shown), a quantity, then chooses seats or lets the
                         system auto-pick neighbouring ones; an itemised bill is shown before the seats are held and paid.
                         Admin dashboard also shows revenue per category.
4. Seat hold + timeout  - seats are held 2 min; background thread "hold-reaper" (ScheduledExecutorService) releases expired holds
5. All-or-nothing multi-seat booking - "B3 B4 B5" books all or none; locks taken in sorted order; Admin menu 4 shows the deadlock and the fix
6. Cancel + waiting list - cancelling (or a hold expiring) automatically books the seat for the first person waiting
7. History + tickets    - unique ticket code per booking, printable text ticket
8. Admin dashboard      - revenue, occupancy per show, most popular seats, double-booking count
9. Live bot simulation  - N threads book/cancel with a live log; p = pause, r = resume, s = stop
10. Saved benchmarks    - every stress test is stored in the DB; compare averages, export CSV

## Concepts shown in the terminal (new)
While you use the app it prints lines like
  [CONCEPT: Deadlock prevention (resource ordering)] your 3 seats are locked in sorted seat-id order ...
Main menu 5 (also customer menu 8, admin menu 11) lists every concept used: multithreading, thread pool, race condition,
mutual exclusion, CAS, pessimistic/optimistic locking, deadlock + prevention, ACID transactions, timeout, daemon thread,
producer-consumer (connection pool), FIFO waiting list, wait/notify, volatile/atomics, synchronizers, password hashing.
Main menu 6 turns the concept messages on/off.

## Concurrency strategies
In memory (BookingService.java): UNSAFE, GLOBAL_LOCK, PER_SEAT_LOCK, CAS
Database (Store.acquire):
  DB_PESSIMISTIC  SELECT ... FOR UPDATE (row lock)            ~ PER_SEAT_LOCK
  DB_OPTIMISTIC   UPDATE ... WHERE version = ? (check rows)   ~ CAS
  DB_NO_LOCK      no protection (benchmark only)              ~ UNSAFE
Safety net: UNIQUE(active_key) on bookings makes a double booking impossible even if the Java logic is wrong
(the BLOCKED column in the benchmark counts how often it saved DB_NO_LOCK).

## Files
Main.java (menus) | Store.java (all SQL + locking) | Db.java (schema + connection pool) | Bots.java | DeadlockDemo.java
StressTest.java | Lab.java (the original in-memory lab) | BookingService.java (original 4 strategies)

## Good demo order
1. Main menu 3 (Lab): UNSAFE race -> double booking, then PER_SEAT_LOCK -> one winner
2. Login alice: menu 2, theatre 1, movie 1, book A1; try A1 again -> "already booked"; cancel; waiting list with a second account
3. Admin: 4 deadlock demo, 3 bots (pause/resume), 1 dashboard, 6 benchmarks
