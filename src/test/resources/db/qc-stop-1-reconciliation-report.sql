-- QC-STOP-1 B8: read-only preview of the stock-ownership reconciliation report, runnable on a
-- database before or after V20261212120000. It changes nothing. Run with psql. The withdrawn
-- quantity (added by that migration) is read through to_jsonb so the script runs on both schemas.
BEGIN READ ONLY;

\echo '1. Open quantity reservations on lots with stock units and no unit link'
SELECT r.tenant_id, b.batch_code, r.id AS reservation_id, r.reference_type, r.reference_id,
       r.reserved_quantity, r.consumed_quantity, r.reserved_quantity - r.consumed_quantity - COALESCE((to_jsonb(r) ->> 'withdrawn_quantity')::numeric, 0) AS remaining,
       r.unit, r.status
FROM production.production_execution_batch_reservation r
JOIN production.production_execution_batch b ON b.id = r.batch_id
WHERE r.is_active AND r.status IN ('ACTIVE', 'PARTIALLY_CONSUMED')
  AND EXISTS (SELECT 1 FROM production.stock_unit s WHERE s.batch_id = r.batch_id AND s.is_active)
  AND NOT EXISTS (SELECT 1 FROM production.stock_unit_allocation a WHERE a.batch_reservation_id = r.id)
ORDER BY r.tenant_id, b.batch_code;

\echo '2. Units marked RESERVED with no active owner'
SELECT s.tenant_id, b.batch_code, s.id AS stock_unit_id, s.barcode, s.current_weight, s.unit,
       s.length, s.length_unit
FROM production.stock_unit s
JOIN production.production_execution_batch b ON b.id = s.batch_id
WHERE s.is_active AND s.status = 'RESERVED'
  AND NOT EXISTS (SELECT 1 FROM production.stock_unit_allocation a
                  WHERE a.stock_unit_id = s.id AND a.status = 'ACTIVE')
ORDER BY s.tenant_id, b.batch_code, s.barcode;

\echo '3. Lots with units whose reserved counter differs from their open reservations (same-unit rows only)'
SELECT b.tenant_id, b.batch_code, b.unit, b.reserved_quantity AS lot_reserved,
       COALESCE(SUM(r.reserved_quantity - r.consumed_quantity - COALESCE((to_jsonb(r) ->> 'withdrawn_quantity')::numeric, 0))
                FILTER (WHERE upper(r.unit) = upper(b.unit)), 0) AS open_same_unit,
       COUNT(r.id) FILTER (WHERE upper(r.unit) <> upper(b.unit)) AS open_other_unit_rows
FROM production.production_execution_batch b
LEFT JOIN production.production_execution_batch_reservation r
       ON r.batch_id = b.id AND r.is_active AND r.status IN ('ACTIVE', 'PARTIALLY_CONSUMED')
WHERE b.is_active
  AND EXISTS (SELECT 1 FROM production.stock_unit s WHERE s.batch_id = b.id AND s.is_active)
GROUP BY b.tenant_id, b.batch_code, b.unit, b.reserved_quantity
HAVING b.reserved_quantity <> COALESCE(SUM(r.reserved_quantity - r.consumed_quantity - COALESCE((to_jsonb(r) ->> 'withdrawn_quantity')::numeric, 0))
                                       FILTER (WHERE upper(r.unit) = upper(b.unit)), 0)
    OR COUNT(r.id) FILTER (WHERE upper(r.unit) <> upper(b.unit)) > 0
ORDER BY b.tenant_id, b.batch_code;

ROLLBACK;
