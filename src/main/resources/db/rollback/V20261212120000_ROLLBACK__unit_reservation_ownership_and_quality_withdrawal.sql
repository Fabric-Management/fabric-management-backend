-- Rollback for V20261212120000 (QC-STOP-1). Refuses while work-order links or withdrawals exist:
-- dropping them would lose ownership evidence. Release or archive them first.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM production.stock_unit_allocation WHERE owner_type = 'WORK_ORDER')
       OR EXISTS (SELECT 1 FROM production.quality_withdrawal) THEN
        RAISE EXCEPTION 'QC-STOP-1 rollback refused: work-order allocations or quality withdrawals exist';
    END IF;
    -- The restored index allows one open reservation per reference and lot, and the old
    -- remainder ignores withdrawn quantities: neither may be left inconsistent.
    IF EXISTS (SELECT 1 FROM production.production_execution_batch_reservation
               WHERE unit_selection OR withdrawn_quantity <> 0) THEN
        RAISE EXCEPTION 'QC-STOP-1 rollback refused: selected-unit reservations or withdrawn quantities exist';
    END IF;
END $$;

DROP INDEX IF EXISTS production.idx_reservation_open_reference;
DROP INDEX IF EXISTS production.uq_reservation_active_ref;
ALTER TABLE production.production_execution_batch_reservation
    DROP CONSTRAINT IF EXISTS ck_reservation_withdrawn_within,
    DROP CONSTRAINT IF EXISTS ck_reservation_unit_selection_work_order;
ALTER TABLE production.production_execution_batch_reservation
    DROP COLUMN IF EXISTS withdrawn_quantity,
    DROP COLUMN IF EXISTS unit_selection;
CREATE UNIQUE INDEX uq_reservation_active_ref
    ON production.production_execution_batch_reservation (batch_id, reference_id, reference_type)
    WHERE status IN ('ACTIVE', 'PARTIALLY_CONSUMED') AND is_active = TRUE;

DROP TABLE IF EXISTS production.stock_ownership_reconciliation;
DROP TABLE IF EXISTS production.quality_withdrawal_replacement;
DROP TABLE IF EXISTS production.quality_withdrawal_unit;
DROP TABLE IF EXISTS production.quality_withdrawal;

DROP INDEX IF EXISTS production.idx_wo_consumption_reservation;
ALTER TABLE production.work_order_consumption DROP COLUMN IF EXISTS batch_reservation_id;

DROP INDEX IF EXISTS production.idx_stock_unit_allocation_work_order;
DROP INDEX IF EXISTS production.idx_stock_unit_allocation_reservation;
ALTER TABLE production.stock_unit_allocation
    DROP CONSTRAINT IF EXISTS chk_stock_unit_allocation_status,
    DROP CONSTRAINT IF EXISTS chk_stock_unit_allocation_release,
    DROP CONSTRAINT IF EXISTS chk_stock_unit_allocation_owner,
    DROP CONSTRAINT IF EXISTS chk_stock_unit_allocation_consumed,
    DROP CONSTRAINT IF EXISTS chk_stock_unit_allocation_quality_block;
ALTER TABLE production.stock_unit_allocation
    DROP COLUMN IF EXISTS owner_type,
    DROP COLUMN IF EXISTS work_order_id,
    DROP COLUMN IF EXISTS consumed_quantity,
    DROP COLUMN IF EXISTS quality_blocked_decision_id,
    DROP COLUMN IF EXISTS quality_blocked_at,
    ALTER COLUMN sales_order_id SET NOT NULL,
    ALTER COLUMN sales_order_line_id SET NOT NULL;
ALTER TABLE production.stock_unit_allocation
    ADD CONSTRAINT stock_unit_allocation_status_check CHECK (status IN ('ACTIVE', 'RELEASED')),
    ADD CONSTRAINT chk_stock_unit_allocation_release CHECK (
        (status = 'ACTIVE' AND released_at IS NULL AND released_by IS NULL)
        OR (status = 'RELEASED' AND released_at IS NOT NULL AND released_by IS NOT NULL
            AND release_reason IS NOT NULL));
