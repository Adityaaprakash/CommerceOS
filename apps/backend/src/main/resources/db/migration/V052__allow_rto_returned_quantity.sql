-- A physically received RTO shipment was shipped but never delivered to the shopper.
-- Ordinary return eligibility remains delivery-gated in application code; this forward-only
-- invariant permits the RTO inspection ledger to close against its shipped shipment quantity.

DO $$
DECLARE
    returned_quantity_constraint text;
BEGIN
    SELECT conname INTO returned_quantity_constraint
    FROM pg_constraint
    WHERE conrelid = 'public.order_items'::regclass
      AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%returned_qty%'
      AND pg_get_constraintdef(oid) LIKE '%delivered_qty%';

    IF returned_quantity_constraint IS NULL THEN
        RAISE EXCEPTION 'Expected returned quantity constraint was not found on public.order_items';
    END IF;
    EXECUTE format('ALTER TABLE public.order_items DROP CONSTRAINT %I', returned_quantity_constraint);
END $$;

ALTER TABLE public.order_items
    ADD CONSTRAINT chk_order_items_returned_shipped CHECK (returned_qty >= 0 AND returned_qty <= shipped_qty);
