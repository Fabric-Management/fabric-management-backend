-- QC-STOP-1: a lot with stock units moves only by unit, and a quality decision can withdraw a
-- reserved unit (ADR-0011 Amendment 3 §A-§C, EXE-D-001..003, ADR-0016 D1).
--
-- One table names the hard owner of a physical unit. The existing partial unique index
-- uq_stock_unit_allocation_active_piece (tenant_id, stock_unit_id) WHERE status = 'ACTIVE' already
-- allows one active owner per unit; a work-order link now lives in the same table, so that rule
-- holds across sales and work orders, concurrent writers included.
--
-- No ownership is derived for existing rows: a RESERVED unit without an allocation and a quantity
-- reservation on a lot with units stay as they are and are reported by the reconciliation read.
SET LOCAL lock_timeout = '5s';

-- ── 1. The allocation names a sales-order line or a work order ───────────────────────────────
ALTER TABLE production.stock_unit_allocation
    ADD COLUMN IF NOT EXISTS owner_type VARCHAR(30) NOT NULL DEFAULT 'SALES_ORDER_LINE',
    ADD COLUMN IF NOT EXISTS work_order_id UUID,
    ADD COLUMN IF NOT EXISTS consumed_quantity NUMERIC(15, 3) NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS quality_blocked_decision_id UUID,
    ADD COLUMN IF NOT EXISTS quality_blocked_at TIMESTAMPTZ,
    ALTER COLUMN sales_order_id DROP NOT NULL,
    ALTER COLUMN sales_order_line_id DROP NOT NULL;

ALTER TABLE production.stock_unit_allocation
    DROP CONSTRAINT IF EXISTS stock_unit_allocation_status_check,
    DROP CONSTRAINT IF EXISTS chk_stock_unit_allocation_release;

ALTER TABLE production.stock_unit_allocation
    ADD CONSTRAINT chk_stock_unit_allocation_status
        CHECK (status IN ('ACTIVE', 'RELEASED', 'CONSUMED')),
    ADD CONSTRAINT chk_stock_unit_allocation_release CHECK (
        (status = 'ACTIVE' AND released_at IS NULL AND released_by IS NULL)
        OR (status IN ('RELEASED', 'CONSUMED') AND released_at IS NOT NULL
            AND released_by IS NOT NULL AND release_reason IS NOT NULL)),
    ADD CONSTRAINT chk_stock_unit_allocation_owner CHECK (
        (owner_type = 'SALES_ORDER_LINE' AND sales_order_id IS NOT NULL
            AND sales_order_line_id IS NOT NULL AND work_order_id IS NULL)
        OR (owner_type = 'WORK_ORDER' AND work_order_id IS NOT NULL
            AND sales_order_id IS NULL AND sales_order_line_id IS NULL)),
    ADD CONSTRAINT chk_stock_unit_allocation_consumed
        CHECK (consumed_quantity >= 0 AND consumed_quantity <= quantity),
    ADD CONSTRAINT chk_stock_unit_allocation_quality_block CHECK (
        (quality_blocked_decision_id IS NULL AND quality_blocked_at IS NULL)
        OR (quality_blocked_decision_id IS NOT NULL AND quality_blocked_at IS NOT NULL));

CREATE INDEX IF NOT EXISTS idx_stock_unit_allocation_work_order
    ON production.stock_unit_allocation (tenant_id, work_order_id, status)
    WHERE work_order_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_stock_unit_allocation_reservation
    ON production.stock_unit_allocation (tenant_id, batch_reservation_id, status);

COMMENT ON TABLE production.stock_unit_allocation IS
    'The one hard owner of a physical stock unit: a sales-order line (SOI D4) or a work order (QC-STOP-1).';
COMMENT ON COLUMN production.stock_unit_allocation.consumed_quantity IS
    'Drawn against this link, in the allocation unit. quantity - consumed_quantity is what the link still holds.';
COMMENT ON COLUMN production.stock_unit_allocation.quality_blocked_decision_id IS
    'Set when a quality decision stopped a unit whose cut is physically recorded (QC-STOP-1 D2): the link stays active so the cut evidence and its verification keep their owner, and the unit is blocked pending reconciliation. Kept after the link closes, as evidence.';

-- ── 1b. Reservations: quality withdrawals beside the held quantity; selected-unit reservations ──
-- R1: a quality withdrawal no longer subtracts from reserved_quantity (which must stay > 0, see
-- ck_reservation_qty_positive): it is recorded in withdrawn_quantity, and the remainder is
-- reserved - consumed - withdrawn. What was held, drawn and withdrawn all stay readable.
-- R2: a work order may hold several reservations of selected units on one lot (one per
-- selection, each unit with its one active owner in stock_unit_allocation). Those rows carry
-- unit_selection = TRUE and leave the one-open-reservation-per-reference rule, which still
-- applies to every quantity reservation and to sales-order piece reservations.
ALTER TABLE production.production_execution_batch_reservation
    ADD COLUMN IF NOT EXISTS withdrawn_quantity NUMERIC(15, 3) NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS unit_selection BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE production.production_execution_batch_reservation
    ADD CONSTRAINT ck_reservation_withdrawn_within CHECK (
        withdrawn_quantity >= 0
        AND consumed_quantity + withdrawn_quantity <= reserved_quantity),
    ADD CONSTRAINT ck_reservation_unit_selection_work_order CHECK (
        unit_selection = FALSE OR reference_type = 'WORK_ORDER');

DROP INDEX IF EXISTS production.uq_reservation_active_ref;
CREATE UNIQUE INDEX uq_reservation_active_ref
    ON production.production_execution_batch_reservation (batch_id, reference_id, reference_type)
    WHERE status IN ('ACTIVE', 'PARTIALLY_CONSUMED') AND is_active = TRUE AND unit_selection = FALSE;
CREATE INDEX IF NOT EXISTS idx_reservation_open_reference
    ON production.production_execution_batch_reservation (tenant_id, reference_id, reference_type)
    WHERE status IN ('ACTIVE', 'PARTIALLY_CONSUMED') AND is_active = TRUE;

COMMENT ON COLUMN production.production_execution_batch_reservation.withdrawn_quantity IS
    'Returned to the lot because a quality decision withdrew units of this reservation (QC-STOP-1 B4). reserved_quantity - consumed_quantity - withdrawn_quantity is what it still holds.';
COMMENT ON COLUMN production.production_execution_batch_reservation.unit_selection IS
    'A work-order reservation of explicitly selected stock units (QC-STOP-1). Several may be open for one work order and lot; the units each have one active owner.';

-- ── 2. A work-order draw names the reservation it debited ────────────────────────────────────
ALTER TABLE production.work_order_consumption
    ADD COLUMN IF NOT EXISTS batch_reservation_id UUID
        REFERENCES production.production_execution_batch_reservation (id);
CREATE INDEX IF NOT EXISTS idx_wo_consumption_reservation
    ON production.work_order_consumption (tenant_id, batch_reservation_id)
    WHERE batch_reservation_id IS NOT NULL;

-- ── 3. Withdrawal: one row per quality decision and affected reservation ─────────────────────
CREATE TABLE IF NOT EXISTS production.quality_withdrawal (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    uid VARCHAR(100) UNIQUE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    deleted_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    quality_decision_id UUID NOT NULL REFERENCES production.quality_decision (id),
    batch_id UUID NOT NULL,
    batch_reservation_id UUID NOT NULL
        REFERENCES production.production_execution_batch_reservation (id),
    owner_type VARCHAR(30) NOT NULL CHECK (owner_type IN ('SALES_ORDER_LINE', 'WORK_ORDER')),
    work_order_id UUID,
    sales_order_id UUID,
    sales_order_line_id UUID,
    outcome VARCHAR(30) NOT NULL CHECK (outcome IN ('QUARANTINED', 'NONCONFORMING')),
    withdrawn_quantity NUMERIC(15, 3) NOT NULL CHECK (withdrawn_quantity >= 0),
    blocked_quantity NUMERIC(15, 3) NOT NULL DEFAULT 0 CHECK (blocked_quantity >= 0),
    unit VARCHAR(20) NOT NULL,
    reservation_closed BOOLEAN NOT NULL DEFAULT FALSE,
    reservation_maker_id UUID,
    withdrawn_by UUID NOT NULL,
    withdrawn_at TIMESTAMPTZ NOT NULL,
    routing_status VARCHAR(20) NOT NULL DEFAULT 'PENDING'
        CHECK (routing_status IN ('PENDING', 'DELIVERED', 'UNRESOLVED')),
    routing_method VARCHAR(40),
    routing_detail VARCHAR(200),
    routed_at TIMESTAMPTZ,
    CONSTRAINT chk_quality_withdrawal_owner CHECK (
        (owner_type = 'SALES_ORDER_LINE' AND sales_order_id IS NOT NULL
            AND sales_order_line_id IS NOT NULL AND work_order_id IS NULL)
        OR (owner_type = 'WORK_ORDER' AND work_order_id IS NOT NULL
            AND sales_order_id IS NULL AND sales_order_line_id IS NULL)),
    CONSTRAINT uq_quality_withdrawal_decision_reservation
        UNIQUE (tenant_id, quality_decision_id, batch_reservation_id)
);
CREATE INDEX IF NOT EXISTS idx_quality_withdrawal_work_order
    ON production.quality_withdrawal (tenant_id, work_order_id) WHERE work_order_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_quality_withdrawal_sales_order
    ON production.quality_withdrawal (tenant_id, sales_order_id) WHERE sales_order_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_quality_withdrawal_batch
    ON production.quality_withdrawal (tenant_id, batch_id);
CREATE INDEX IF NOT EXISTS idx_quality_withdrawal_routing
    ON production.quality_withdrawal (tenant_id, routing_status);

CREATE TABLE IF NOT EXISTS production.quality_withdrawal_unit (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    uid VARCHAR(100) UNIQUE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    deleted_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    withdrawal_id UUID NOT NULL REFERENCES production.quality_withdrawal (id),
    stock_unit_id UUID NOT NULL,
    allocation_id UUID NOT NULL REFERENCES production.stock_unit_allocation (id),
    quantity NUMERIC(15, 3) NOT NULL CHECK (quantity >= 0),
    unit VARCHAR(20) NOT NULL,
    blocked BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT uq_quality_withdrawal_unit UNIQUE (tenant_id, withdrawal_id, stock_unit_id)
);
CREATE INDEX IF NOT EXISTS idx_quality_withdrawal_unit_stock_unit
    ON production.quality_withdrawal_unit (tenant_id, stock_unit_id);

-- A replacement reservation made for a withdrawal (EXE-D-003). request_key makes a retry safe.
CREATE TABLE IF NOT EXISTS production.quality_withdrawal_replacement (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    uid VARCHAR(100) UNIQUE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    deleted_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    withdrawal_id UUID NOT NULL REFERENCES production.quality_withdrawal (id),
    batch_reservation_id UUID NOT NULL
        REFERENCES production.production_execution_batch_reservation (id),
    quantity NUMERIC(15, 3) NOT NULL CHECK (quantity > 0),
    unit VARCHAR(20) NOT NULL,
    request_key UUID NOT NULL,
    replaced_by UUID NOT NULL,
    replaced_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_quality_withdrawal_replacement_request
        UNIQUE (tenant_id, withdrawal_id, request_key),
    CONSTRAINT uq_quality_withdrawal_replacement_reservation
        UNIQUE (tenant_id, batch_reservation_id)
);
CREATE INDEX IF NOT EXISTS idx_quality_withdrawal_replacement_withdrawal
    ON production.quality_withdrawal_replacement (tenant_id, withdrawal_id);

-- ── 4. Controlled releases of ownership that has no unit evidence (B8) ───────────────────────
CREATE TABLE IF NOT EXISTS production.stock_ownership_reconciliation (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    uid VARCHAR(100) UNIQUE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    deleted_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    kind VARCHAR(40) NOT NULL
        CHECK (kind IN ('QUANTITY_RESERVATION_RELEASED', 'OWNERLESS_UNIT_RELEASED')),
    batch_id UUID NOT NULL,
    batch_reservation_id UUID,
    stock_unit_id UUID,
    released_quantity NUMERIC(15, 3) NOT NULL CHECK (released_quantity >= 0),
    unit VARCHAR(20) NOT NULL,
    consumed_quantity_kept NUMERIC(15, 3) NOT NULL DEFAULT 0,
    reason TEXT NOT NULL CHECK (length(btrim(reason)) > 0),
    reconciled_by UUID NOT NULL,
    reconciled_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT chk_stock_ownership_reconciliation_subject CHECK (
        (kind = 'QUANTITY_RESERVATION_RELEASED' AND batch_reservation_id IS NOT NULL
            AND stock_unit_id IS NULL)
        OR (kind = 'OWNERLESS_UNIT_RELEASED' AND stock_unit_id IS NOT NULL
            AND batch_reservation_id IS NULL))
);
CREATE INDEX IF NOT EXISTS idx_stock_ownership_reconciliation_batch
    ON production.stock_ownership_reconciliation (tenant_id, batch_id);

-- ── 5. Tenant isolation and runtime privileges ───────────────────────────────────────────────
DO $$
DECLARE
    relation TEXT;
BEGIN
    FOREACH relation IN ARRAY ARRAY[
        'quality_withdrawal', 'quality_withdrawal_unit',
        'quality_withdrawal_replacement', 'stock_ownership_reconciliation']
    LOOP
        EXECUTE format('ALTER TABLE production.%I ENABLE ROW LEVEL SECURITY', relation);
        EXECUTE format('ALTER TABLE production.%I FORCE ROW LEVEL SECURITY', relation);
        EXECUTE format(
            'CREATE POLICY rls_tenant_isolation ON production.%I FOR ALL'
            || ' USING (tenant_id = current_setting(''app.current_tenant'', true)::UUID)'
            || ' WITH CHECK (tenant_id = current_setting(''app.current_tenant'', true)::UUID)',
            relation);
    END LOOP;

    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'fabric_app') THEN
        GRANT SELECT, INSERT, UPDATE ON production.quality_withdrawal TO fabric_app;
        REVOKE DELETE ON production.quality_withdrawal FROM fabric_app;
        -- Evidence rows are written once.
        GRANT SELECT, INSERT ON production.quality_withdrawal_unit,
            production.quality_withdrawal_replacement,
            production.stock_ownership_reconciliation TO fabric_app;
        REVOKE UPDATE, DELETE ON production.quality_withdrawal_unit,
            production.quality_withdrawal_replacement,
            production.stock_ownership_reconciliation FROM fabric_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'fabric_system') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON production.quality_withdrawal TO fabric_system;
        GRANT SELECT, INSERT, DELETE ON production.quality_withdrawal_unit,
            production.quality_withdrawal_replacement,
            production.stock_ownership_reconciliation TO fabric_system;
        REVOKE UPDATE ON production.quality_withdrawal_unit,
            production.quality_withdrawal_replacement,
            production.stock_ownership_reconciliation FROM fabric_system;
    END IF;
END $$;

COMMENT ON TABLE production.quality_withdrawal IS
    'A quality decision released stock from one reservation (QC-STOP-1 B4, B5). One row per decision and reservation.';
COMMENT ON TABLE production.quality_withdrawal_unit IS
    'The units a withdrawal released, with the allocation closed and the amount returned.';
COMMENT ON TABLE production.quality_withdrawal_replacement IS
    'A reservation made from the source lot to replace withdrawn stock (EXE-D-003).';
COMMENT ON TABLE production.stock_ownership_reconciliation IS
    'Audited release of a reservation or reserved unit whose owner could not be established (QC-STOP-1 B8).';
