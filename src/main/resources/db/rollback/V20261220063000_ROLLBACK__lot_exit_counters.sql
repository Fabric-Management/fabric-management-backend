-- Rollback for V20261220063000 (STOCK-BALANCE-1 slice 1).
--
-- Refuses while any lot has a dispatched or disposed quantity, or any DISPOSAL movement exists:
-- dropping them would put stock that left back on hand.
--
-- The whole script is one transaction. A refusal aborts it, so a client that keeps going after an
-- error (psql without ON_ERROR_STOP) cannot reach the statements below the check: they fail in the
-- aborted transaction and the final COMMIT rolls back. Both tables are locked before the check so
-- that no exit can be written between the check and the change.
BEGIN;

LOCK TABLE production.production_execution_batch,
           production.production_execution_inventory_transaction
    IN ACCESS EXCLUSIVE MODE;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM production.production_execution_batch
               WHERE dispatched_quantity <> 0 OR disposed_quantity <> 0)
       OR EXISTS (SELECT 1 FROM production.production_execution_inventory_transaction
                  WHERE transaction_type = 'DISPOSAL') THEN
        RAISE EXCEPTION 'STOCK-BALANCE-1 rollback refused: dispatched or disposed stock exists';
    END IF;
END $$;

ALTER TABLE production.production_execution_inventory_transaction
    DROP CONSTRAINT ck_inv_txn_type_valid;

ALTER TABLE production.production_execution_inventory_transaction
    ADD CONSTRAINT ck_inv_txn_type_valid CHECK (
        transaction_type IN (
            'RECEIPT', 'CONSUMPTION', 'WASTE', 'ADJUSTMENT', 'TRANSFER', 'RETURN', 'SAMPLE',
            'RESERVATION', 'RESERVATION_RELEASE', 'SPLIT_OUT', 'SPLIT_IN', 'TRANSFER_OUT',
            'TRANSFER_IN', 'QUALITY_TEST', 'SHIPMENT_DISPATCH', 'SHIPMENT_RETURN'
        )
    );

ALTER TABLE production.production_execution_batch
    DROP CONSTRAINT ck_qty_nonneg,
    DROP CONSTRAINT ck_qty_bounds;

ALTER TABLE production.production_execution_batch
    ADD CONSTRAINT ck_qty_nonneg CHECK (
        quantity >= 0 AND reserved_quantity >= 0 AND consumed_quantity >= 0 AND waste_quantity >= 0
    ),
    ADD CONSTRAINT ck_qty_bounds CHECK (reserved_quantity + consumed_quantity <= quantity);

ALTER TABLE production.production_execution_batch
    DROP COLUMN dispatched_quantity,
    DROP COLUMN disposed_quantity;

COMMIT;
