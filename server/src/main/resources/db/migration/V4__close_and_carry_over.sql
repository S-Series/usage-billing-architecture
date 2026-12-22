-- 월 마감과 이월.
-- period_id는 완료 시각이 속한 달(사용한 달)이고, billing_period_id는 그 사용량이 실리는 청구서의 달이다.
-- 평소에는 둘이 같다. 사용한 달이 이미 마감된 뒤에 도착한 사용량만 다음 열린 달로 이월되어 둘이 달라진다.
ALTER TABLE usage_sharded ADD COLUMN billing_period_id text REFERENCES billing_periods (period_id);
UPDATE usage_sharded SET billing_period_id = period_id;
ALTER TABLE usage_sharded ALTER COLUMN billing_period_id SET NOT NULL;
ALTER TABLE usage_sharded DROP CONSTRAINT usage_sharded_pkey;
ALTER TABLE usage_sharded ADD PRIMARY KEY
    (tenant_id, model, metric_type, status, started_hour, period_id, billing_period_id, ingested_date, shard_id);
CREATE INDEX usage_sharded_by_billing_period ON usage_sharded (billing_period_id, tenant_id);

-- 청구서 줄에도 사용한 달을 남긴다. 청구서의 달과 다르면 이월된 줄이다.
ALTER TABLE invoice_lines ADD COLUMN usage_period_id text REFERENCES billing_periods (period_id);
UPDATE invoice_lines l SET usage_period_id = i.period_id FROM invoices i WHERE i.invoice_id = l.invoice_id;
ALTER TABLE invoice_lines ALTER COLUMN usage_period_id SET NOT NULL;
ALTER TABLE invoice_lines DROP CONSTRAINT invoice_lines_pkey;
ALTER TABLE invoice_lines ADD PRIMARY KEY (invoice_id, usage_period_id, model, metric_type, price_version_id);
