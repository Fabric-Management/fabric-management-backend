-- QC-STOP-1 B5: tell the person who must replace stock that a quality decision withdrew it.
-- Seeds the golden tenant for future onboarding and backfills existing operational tenants,
-- following the FIBER-QC-2 pattern (V20261126110000).
DO $stock_unit_withdrawn_notification_role$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_roles
        WHERE rolname = current_user AND (rolsuper OR rolbypassrls)
    ) THEN
        RAISE EXCEPTION 'QC-STOP-1 notification seed requires an active SUPERUSER or BYPASSRLS database role'
            USING ERRCODE = '42501';
    END IF;
END;
$stock_unit_withdrawn_notification_role$;

-- A notice can name a second record that qualifies its reference: for WORK_ORDER_WITHDRAWAL the
-- reference is the work order and the detail is the quality withdrawal.
ALTER TABLE notification.notification_log ADD COLUMN IF NOT EXISTS reference_detail_id UUID;
COMMENT ON COLUMN notification.notification_log.reference_detail_id IS
    'Second identifier qualifying reference_id; for WORK_ORDER_WITHDRAWAL the quality withdrawal.';

INSERT INTO i18n.translation_key
    (tenant_id, key_code, module, default_value)
SELECT tenant.id, wording.key_code, 'NOTIFICATION', wording.english
FROM common_tenant.common_tenant tenant
CROSS JOIN (VALUES
    ('notification.stock_unit_withdrawn_by_quality.title', 'Stock for {ownerKindLabel} {ownerNumber} was withdrawn by a quality decision'),
    ('notification.stock_unit_withdrawn_by_quality.body', 'Quality decision for lot {batchCode}: {outcomeLabel}. Withdrawn from {ownerKindLabel} {ownerNumber}: {unitKindLabel} {units}. Choose replacement stock.'),
    ('notification.label.ownerKind.WORK_ORDER', 'work order'),
    ('notification.label.ownerKind.SALES_ORDER', 'sales order'),
    ('notification.label.outcome.QUARANTINED', 'quarantined'),
    ('notification.label.outcome.NONCONFORMING', 'not conforming'),
    ('notification.label.unitKind.BALE', 'bales'),
    ('notification.label.unitKind.ROLL', 'rolls'),
    ('notification.label.unitKind.BOBBIN', 'bobbins'),
    ('notification.label.unitKind.SACK', 'sacks'),
    ('notification.label.unitKind.CARTON', 'cartons'),
    ('notification.label.unitKind.DRUM', 'drums'),
    ('notification.label.unitKind.BAG', 'bags'),
    ('notification.label.unitKind.PALLET', 'pallets'),
    ('notification.label.unitKind.CONE', 'cones'),
    ('notification.label.unitKind.HANK', 'hanks'),
    ('notification.label.unitKind.UNIT', 'stock units')
) AS wording(key_code, english)
WHERE tenant.deleted_at IS NULL
  AND tenant.id <> '00000000-0000-0000-0000-000000000000'
  AND (tenant.type <> 'TEMPLATE' OR tenant.id = '00000000-0000-0000-ffff-000000000001')
ON CONFLICT (tenant_id, key_code) DO NOTHING;

INSERT INTO i18n.translation_value
    (tenant_id, translation_key_id, locale, value, is_override)
SELECT key.tenant_id, key.id, language.locale,
       CASE language.locale WHEN 'EN' THEN key.default_value ELSE wording.turkish END, FALSE
FROM i18n.translation_key key
JOIN (VALUES
    ('notification.stock_unit_withdrawn_by_quality.title', '{ownerKindLabel} {ownerNumber} için ayrılan stok kalite kararıyla geri çekildi'),
    ('notification.stock_unit_withdrawn_by_quality.body', '{batchCode} partisi için kalite kararı: {outcomeLabel}. {ownerKindLabel} {ownerNumber} kaydından geri çekilen {unitKindLabel}: {units}. Yerine stok seçin.'),
    ('notification.label.ownerKind.WORK_ORDER', 'İş emri'),
    ('notification.label.ownerKind.SALES_ORDER', 'Satış siparişi'),
    ('notification.label.outcome.QUARANTINED', 'karantinaya alındı'),
    ('notification.label.outcome.NONCONFORMING', 'uygunsuz bulundu'),
    ('notification.label.unitKind.BALE', 'balyalar'),
    ('notification.label.unitKind.ROLL', 'toplar'),
    ('notification.label.unitKind.BOBBIN', 'bobinler'),
    ('notification.label.unitKind.SACK', 'çuvallar'),
    ('notification.label.unitKind.CARTON', 'koliler'),
    ('notification.label.unitKind.DRUM', 'variller'),
    ('notification.label.unitKind.BAG', 'torbalar'),
    ('notification.label.unitKind.PALLET', 'paletler'),
    ('notification.label.unitKind.CONE', 'konikler'),
    ('notification.label.unitKind.HANK', 'çileler'),
    ('notification.label.unitKind.UNIT', 'stok birimleri')
) AS wording(key_code, turkish) ON key.key_code = wording.key_code
JOIN common_tenant.common_tenant tenant ON tenant.id = key.tenant_id
CROSS JOIN (VALUES ('EN'), ('TR')) AS language(locale)
WHERE tenant.deleted_at IS NULL
  AND tenant.id <> '00000000-0000-0000-0000-000000000000'
  AND (tenant.type <> 'TEMPLATE' OR tenant.id = '00000000-0000-0000-ffff-000000000001')
ON CONFLICT (translation_key_id, locale, tenant_id) DO NOTHING;

-- In-app is always delivered. E-mail is off by default and available by preference.
INSERT INTO notification.notification_template
    (tenant_id, event_type, channel, title_key, body_key, importance, delivery_type, enabled_by_default)
SELECT tenant.id, 'STOCK_UNIT_WITHDRAWN_BY_QUALITY', channel.name,
       'notification.stock_unit_withdrawn_by_quality.title',
       'notification.stock_unit_withdrawn_by_quality.body',
       'HIGH', 'INSTANT', FALSE
FROM common_tenant.common_tenant tenant
CROSS JOIN (VALUES ('IN_APP'), ('EMAIL')) AS channel(name)
WHERE tenant.deleted_at IS NULL
  AND tenant.id <> '00000000-0000-0000-0000-000000000000'
  AND (tenant.type <> 'TEMPLATE' OR tenant.id = '00000000-0000-0000-ffff-000000000001')
ON CONFLICT (tenant_id, event_type, channel) DO NOTHING;
