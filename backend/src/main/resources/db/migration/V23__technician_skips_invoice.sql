-- Some technicians' work is never invoiced. Alex mostly repairs cars for
-- family and friends, so a ticket he is on goes straight from the shop to
-- History: COMPLETED in place of READY_FOR_INVOICE, never on the Invoices page.
-- A flag on the roster rather than a name in the code, so it survives a
-- rename and can be given to someone else with one UPDATE.
ALTER TABLE technicians
    ADD COLUMN skips_invoice boolean NOT NULL DEFAULT false;

UPDATE technicians
SET skips_invoice = true
WHERE lower(full_name) = 'alex';

-- Tickets already waiting on an invoice that will never be written.
-- actual_completion_date is already set at READY_FOR_INVOICE, so
-- tickets_completion_matches_status holds without touching it.
UPDATE service_tickets
SET status = 'COMPLETED'
WHERE status = 'READY_FOR_INVOICE'
    AND id IN (
        SELECT tt.ticket_id
        FROM ticket_technicians tt
            JOIN technicians t ON t.id = tt.technician_id
        WHERE t.skips_invoice);
