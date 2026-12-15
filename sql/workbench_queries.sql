-- Useful queries for MySQL Workbench.
-- Run the app once with use_mysql=true first, so the database and tables exist.
-- In Workbench: open this file (File > Open SQL Script), put the cursor on a query and press Ctrl+Enter.

USE ticketbooking;

-- 1. All tables the app created
SHOW TABLES;

-- 2. Every booking with customer, theatre, city, movie and seat (booking_details is a view the app creates)
SELECT * FROM booking_details ORDER BY booked_at DESC;

-- 3. How many seats are booked in total
SELECT COUNT(*) AS seats_booked FROM seats s JOIN events e ON e.id = s.event_id
WHERE s.status = 'BOOKED' AND e.benchmark = FALSE;

-- 4. Booked / free seats for every movie in every theatre (show_occupancy is a view the app creates)
SELECT * FROM show_occupancy ORDER BY booked_seats DESC, theatre;

-- 5. Only the shows that have bookings
SELECT theatre, city, movie, show_time, booked_seats, free_seats
FROM show_occupancy WHERE booked_seats > 0;

-- 6. Seats booked per theatre
SELECT theatre, city, SUM(booked_seats) AS booked, SUM(total_seats) AS total
FROM show_occupancy GROUP BY theatre, city ORDER BY booked DESC;

-- 7. All 10 theatres and their cities
SELECT * FROM theatres;

-- 8. The 10 movies of theatre 1
SELECT id, title, show_time FROM events WHERE theatre_id = 1 ORDER BY show_time;

-- 9. Bookings of one customer (change 'alice')
SELECT * FROM booking_details WHERE customer = 'alice';

-- 10. Total money collected (active tickets only)
SELECT COUNT(*) AS tickets, SUM(price) AS revenue FROM booking_details WHERE status = 'ACTIVE';

-- 11. Revenue per seat category
SELECT category, COUNT(*) AS tickets, SUM(price) AS revenue
FROM booking_details WHERE status = 'ACTIVE' GROUP BY category ORDER BY revenue DESC;

-- 12. Which seats of one show are booked (change the movie and theatre)
SELECT seat, customer, status FROM booking_details
WHERE movie = 'Monsoon Express' AND theatre = 'Galaxy Cinemas' AND status = 'ACTIVE';

-- 13. Registered users (passwords are stored only as salted hashes)
SELECT id, name, role FROM users;

-- 14. Last 20 actions (holds, bookings, cancellations, deadlock demo ...)
SELECT * FROM audit_log ORDER BY id DESC LIMIT 20;

-- 15. Proof there are no double bookings (should return no rows)
SELECT seat_id, COUNT(*) FROM bookings WHERE status = 'ACTIVE' GROUP BY seat_id HAVING COUNT(*) > 1;
