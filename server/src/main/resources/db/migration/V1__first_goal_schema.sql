-- 첫 구현 목표용 테이블. 설명은 docs/06-schema.md.
CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE tenants (
    tenant_id   text PRIMARY KEY,
    name        text NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

-- 적용 기간이 있는 단가. 같은 모델과 항목의 기간은 겹칠 수 없다.
CREATE TABLE price_versions (
    price_version_id  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    model             text NOT NULL,
    metric_type       text NOT NULL CHECK (metric_type IN ('input_tokens', 'output_tokens')),
    unit_price        numeric(18, 10) NOT NULL CHECK (unit_price >= 0),
    effective_from    timestamptz NOT NULL,
    effective_to      timestamptz,
    CHECK (effective_to IS NULL OR effective_to > effective_from),
    -- 단가는 정시(00분)에만 바뀐다 (C-35)
    CHECK (mod(extract(epoch FROM effective_from), 3600) = 0),
    CHECK (effective_to IS NULL OR mod(extract(epoch FROM effective_to), 3600) = 0),
    EXCLUDE USING gist (
        model WITH =,
        metric_type WITH =,
        tstzrange(effective_from, effective_to, '[)') WITH &&
    )
);

-- 청구 구간. 경계는 UTC (C-34).
CREATE TABLE billing_periods (
    period_id    text PRIMARY KEY,
    start_at     timestamptz NOT NULL,
    end_at       timestamptz NOT NULL,
    grace_until  timestamptz NOT NULL,
    status       text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLOSED')),
    closed_at    timestamptz
);

-- 큐 구역별 책갈피. next_offset은 다음에 읽을 위치.
CREATE TABLE queue_offsets (
    topic         text    NOT NULL,
    partition_no  integer NOT NULL,
    next_offset   bigint  NOT NULL,
    updated_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (topic, partition_no)
);

-- event_id 중복의 최종 방어선.
CREATE TABLE processed_events (
    event_id     text PRIMARY KEY,
    tenant_id    text NOT NULL,
    ingested_at  timestamptz NOT NULL
);

-- 사전 집계 행. 키가 같은 사용량은 한 행에 더한다.
CREATE TABLE usage_sharded (
    tenant_id      text    NOT NULL,
    model          text    NOT NULL,
    metric_type    text    NOT NULL CHECK (metric_type IN ('input_tokens', 'output_tokens')),
    status         text    NOT NULL CHECK (status IN ('succeeded', 'failed')),
    started_hour   timestamptz NOT NULL,
    period_id      text    NOT NULL REFERENCES billing_periods (period_id),
    ingested_date  date    NOT NULL,
    shard_id       integer NOT NULL,
    amount         bigint  NOT NULL CHECK (amount >= 0),
    event_count    bigint  NOT NULL CHECK (event_count >= 0),
    PRIMARY KEY (tenant_id, model, metric_type, status, started_hour, period_id, ingested_date, shard_id)
);

CREATE TABLE invoices (
    invoice_id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id              text NOT NULL REFERENCES tenants (tenant_id),
    period_id              text NOT NULL REFERENCES billing_periods (period_id),
    exact_amount           numeric(30, 10) NOT NULL,
    total_amount           numeric(20, 0)  NOT NULL,
    reconciliation_status  text NOT NULL DEFAULT 'NOT_CHECKED'
                           CHECK (reconciliation_status IN ('NOT_CHECKED', 'MATCHED', 'MISMATCHED')),
    issued_at              timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, period_id)
);

-- 청구서의 근거. 어느 단가 버전으로 몇 토큰을 계산했는지 남긴다.
CREATE TABLE invoice_lines (
    invoice_id        bigint NOT NULL REFERENCES invoices (invoice_id),
    model             text   NOT NULL,
    metric_type       text   NOT NULL,
    price_version_id  bigint NOT NULL REFERENCES price_versions (price_version_id),
    quantity          bigint NOT NULL,
    unit_price        numeric(18, 10) NOT NULL,
    amount            numeric(30, 10) NOT NULL,
    PRIMARY KEY (invoice_id, model, metric_type, price_version_id)
);
