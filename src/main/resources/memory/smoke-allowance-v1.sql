-- Cost-control evidence, never world-bound and never automatically expired/reset.
-- There is no refund operation. A reused run UUID cannot gain another dispatch.
CREATE TABLE IF NOT EXISTS epicai_minds_smoke_allowances (
    run_id UUID PRIMARY KEY,
    reservations INTEGER NOT NULL CHECK (reservations IN (0,1)),
    reservation_id UUID,
    CHECK ((reservations=0 AND reservation_id IS NULL) OR (reservations=1 AND reservation_id IS NOT NULL))
);
