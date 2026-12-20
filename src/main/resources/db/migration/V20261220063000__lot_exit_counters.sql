-- STOCK-BALANCE-1 slice 1 (ADR-0017 exit counters).
-- A lot records what left it without being consumed by production: gross dispatch and physical
-- disposal. What is physically present is quantity - consumed - dispatched - disposed; waste stays
-- the part of consumption recorded as process loss.
--
-- No existing quantity is reclassified here. Earlier disposals were written as consumption plus
-- waste; a WASTE movement alone does not prove a disposal, so that repair needs its own evidence.

ALTER TABLE production.production_execution_batch
    ADD COLUMN dispatched_quantity NUMERIC(15, 3) NOT NULL DEFAULT 0,
    ADD COLUMN disposed_quantity NUMERIC(15, 3) NOT NULL DEFAULT 0;

COMMENT ON COLUMN production.production_execution_batch.dispatched_quantity IS
    'Gross quantity that left on outbound shipments, in the lot measure. A return never reduces it.';
COMMENT ON COLUMN production.production_execution_batch.disposed_quantity IS
    'Unused stock physically destroyed, in the lot measure. Not consumption and not process loss.';

ALTER TABLE production.production_execution_batch
    DROP CONSTRAINT ck_qty_nonneg,
    DROP CONSTRAINT ck_qty_bounds;

ALTER TABLE production.production_execution_batch
    ADD CONSTRAINT ck_qty_nonneg CHECK (
        quantity >= 0
        AND reserved_quantity >= 0
        AND consumed_quantity >= 0
        AND waste_quantity >= 0
        AND dispatched_quantity >= 0
        AND disposed_quantity >= 0
    ),
    ADD CONSTRAINT ck_qty_bounds CHECK (
        reserved_quantity + consumed_quantity + dispatched_quantity + disposed_quantity <= quantity
    );

-- A disposal is its own movement type; WASTE keeps meaning process loss of consumed material.
ALTER TABLE production.production_execution_inventory_transaction
    DROP CONSTRAINT ck_inv_txn_type_valid;

ALTER TABLE production.production_execution_inventory_transaction
    ADD CONSTRAINT ck_inv_txn_type_valid CHECK (
        transaction_type IN (
            'RECEIPT',
            'CONSUMPTION',
            'WASTE',
            'ADJUSTMENT',
            'TRANSFER',
            'RETURN',
            'SAMPLE',
            'RESERVATION',
            'RESERVATION_RELEASE',
            'SPLIT_OUT',
            'SPLIT_IN',
            'TRANSFER_OUT',
            'TRANSFER_IN',
            'QUALITY_TEST',
            'SHIPMENT_DISPATCH',
            'SHIPMENT_RETURN',
            'DISPOSAL'
        )
    );
