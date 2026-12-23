INSERT INTO tenant (id)
SELECT 'alpha' WHERE NOT EXISTS (SELECT 1 FROM tenant WHERE id = 'alpha');

INSERT INTO tenant (id)
SELECT 'beta' WHERE NOT EXISTS (SELECT 1 FROM tenant WHERE id = 'beta');

INSERT INTO payment (tenant_id, payment_id, amount_cents, currency, state)
SELECT 'alpha', 'pay-demo', 5000, 'BRL', 'PENDING'
WHERE NOT EXISTS (SELECT 1 FROM payment WHERE tenant_id = 'alpha' AND payment_id = 'pay-demo');

INSERT INTO payment (tenant_id, payment_id, amount_cents, currency, state)
SELECT 'beta', 'pay-demo', 7900, 'BRL', 'PENDING'
WHERE NOT EXISTS (SELECT 1 FROM payment WHERE tenant_id = 'beta' AND payment_id = 'pay-demo');
