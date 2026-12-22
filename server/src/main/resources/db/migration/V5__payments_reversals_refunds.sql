-- 결제, 번복, 환불.

-- 이벤트가 어느 달의 청구에 실렸는지. 번복할 때 고칠 청구서를 찾는 데 쓴다.
-- 이 열이 생기기 전에 반영된 이벤트는 비어 있고, 그때는 이월이 없었으므로 사용한 달과 같다.
ALTER TABLE processed_events ADD COLUMN billing_period_id text;

-- 청구서 한 장에 결제 한 건.
CREATE TABLE payments (
    payment_id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    invoice_id            bigint NOT NULL UNIQUE REFERENCES invoices (invoice_id),
    amount                numeric(20, 0) NOT NULL CHECK (amount > 0),
    status                text NOT NULL CHECK (status IN ('REQUESTED', 'PAID', 'FAILED')),
    provider              text NOT NULL,
    provider_payment_key  text,
    idempotency_key       text NOT NULL UNIQUE,
    last_error            text,
    requested_at          timestamptz NOT NULL DEFAULT now(),
    completed_at          timestamptz
);

-- 초과 청구의 번복 (C-14). 청구서와 집계는 고치지 않고 차감 기록을 덧붙인다.
-- 한 이벤트는 한 번만 번복할 수 있다.
CREATE TABLE billing_adjustments (
    adjustment_id  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    invoice_id     bigint NOT NULL REFERENCES invoices (invoice_id),
    tenant_id      text   NOT NULL REFERENCES tenants (tenant_id),
    event_id       text   NOT NULL UNIQUE,
    exact_amount   numeric(30, 10) NOT NULL CHECK (exact_amount >= 0),   -- 덜어 내는 금액. 반올림하지 않음
    reason         text   NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now()
);

-- 환불. 결제 회사를 부르기 전에 먼저 적고, 부른 뒤 결과를 적는다.
-- 같은 idempotency_key로 다시 불러도 결제 회사는 한 번만 환불한다.
CREATE TABLE refunds (
    refund_id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    invoice_id           bigint NOT NULL REFERENCES invoices (invoice_id),
    payment_id           bigint NOT NULL REFERENCES payments (payment_id),
    amount               numeric(20, 0) NOT NULL CHECK (amount > 0),
    status               text NOT NULL CHECK (status IN ('REQUESTED', 'SUCCEEDED', 'FAILED', 'NEEDS_ATTENTION')),
    idempotency_key      text NOT NULL UNIQUE,
    attempts             integer NOT NULL DEFAULT 0,
    last_error           text,
    provider_refund_key  text,
    requested_at         timestamptz NOT NULL DEFAULT now(),
    last_attempt_at      timestamptz,
    completed_at         timestamptz
);

-- 가짜 결제 회사의 장부. 실제 결제 회사를 붙이면 쓰지 않는다.
-- 우리 쪽 기록(payments, refunds)과 따로 두어, 두 장부가 맞는지 비교할 수 있게 한다.
CREATE TABLE fake_gateway_ledger (
    idempotency_key  text PRIMARY KEY,
    kind             text NOT NULL CHECK (kind IN ('CHARGE', 'REFUND')),
    payment_key      text NOT NULL,
    result_key       text NOT NULL,
    amount           numeric(20, 0) NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now()
);
