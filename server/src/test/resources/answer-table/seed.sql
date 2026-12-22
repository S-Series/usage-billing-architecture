-- 첫 정답표의 고객과 연습용 단가 (docs/05-scenario-data.md 7장). 시각은 모두 UTC.
INSERT INTO tenants (tenant_id, name) VALUES ('tenant_A', '고객 A');

INSERT INTO price_versions (model, metric_type, unit_price, effective_from, effective_to) VALUES
    ('neon',       'input_tokens',  0.001,  '2026-01-01T00:00:00Z', '2026-01-15T00:00:00Z'),
    ('neon',       'input_tokens',  0.0012, '2026-01-15T00:00:00Z', '2026-02-01T00:00:00Z'),
    ('neon',       'input_tokens',  0.0015, '2026-02-01T00:00:00Z', NULL),
    ('neon',       'output_tokens', 0.002,  '2026-01-01T00:00:00Z', NULL),
    ('4-hydrogen', 'input_tokens',  0.02,   '2026-01-01T00:00:00Z', NULL),
    ('4-hydrogen', 'output_tokens', 0.04,   '2026-01-01T00:00:00Z', NULL);
