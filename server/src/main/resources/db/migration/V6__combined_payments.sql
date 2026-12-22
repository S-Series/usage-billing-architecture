-- 결제 한 건이 청구서 여러 장을 한꺼번에 받는다.
-- 최소 결제 금액에 못 미친 청구서는 그대로 두었다가, 다음 달 청구서와 합친 금액이 최소 금액을 넘을 때 함께 받는다.
--
-- 결제도 환불처럼 세 걸음으로 나눈다.
--   REQUESTED   결제할 것을 적었다. 고객이 결제창에서 승인하기를 기다린다.
--   CONFIRMING  결제 회사에 승인을 요청하기 직전에 적는다. 여기서 끊기면 같은 주문 번호로 다시 물어 이어 간다.
--   PAID        받았다.
--   FAILED      받지 못한 것이 확실하다.
--   SUPERSEDED  승인 전에 새 결제로 바뀌었다(금액이 달라졌거나 결제를 다시 시작함). 이 주문 번호로는 승인하지 않는다.
--   NEEDS_ATTENTION  여러 번 물어도 받았는지 알 수 없다. 사람이 확인한다.

ALTER TABLE payments ADD COLUMN tenant_id text REFERENCES tenants (tenant_id);
ALTER TABLE payments ADD COLUMN order_id text;
ALTER TABLE payments ADD COLUMN attempts integer NOT NULL DEFAULT 0;
ALTER TABLE payments ADD COLUMN last_attempt_at timestamptz;

UPDATE payments p
   SET tenant_id = i.tenant_id, order_id = p.idempotency_key
  FROM invoices i
 WHERE i.invoice_id = p.invoice_id;

ALTER TABLE payments ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE payments ALTER COLUMN order_id SET NOT NULL;
ALTER TABLE payments ADD CONSTRAINT payments_order_id_key UNIQUE (order_id);

-- 결제가 어느 청구서의 얼마를 받은 것인지.
CREATE TABLE payment_invoices (
    payment_id  bigint NOT NULL REFERENCES payments (payment_id),
    invoice_id  bigint NOT NULL REFERENCES invoices (invoice_id),
    amount      numeric(20, 0) NOT NULL CHECK (amount > 0),
    PRIMARY KEY (payment_id, invoice_id)
);
CREATE INDEX payment_invoices_by_invoice ON payment_invoices (invoice_id);

INSERT INTO payment_invoices (payment_id, invoice_id, amount)
SELECT payment_id, invoice_id, amount FROM payments;

ALTER TABLE payments DROP COLUMN invoice_id;
ALTER TABLE payments DROP COLUMN idempotency_key;

ALTER TABLE payments DROP CONSTRAINT payments_status_check;
ALTER TABLE payments ADD CONSTRAINT payments_status_check
    CHECK (status IN ('REQUESTED', 'CONFIRMING', 'PAID', 'FAILED', 'SUPERSEDED', 'NEEDS_ATTENTION'));

-- 예전 방식에서 승인 결과를 적지 못하고 남은 결제는 닫는다. 그 주문 번호로는 더 승인하지 않는다.
UPDATE payments SET status = 'SUPERSEDED' WHERE status = 'REQUESTED';

-- 끝나지 않은 결제는 고객마다 하나뿐이다. 같은 청구서를 두 결제가 동시에 받으려는 일을 DB가 막는다.
CREATE UNIQUE INDEX payments_one_open_per_tenant
    ON payments (tenant_id)
    WHERE status IN ('REQUESTED', 'CONFIRMING', 'NEEDS_ATTENTION');

-- 환불마다 바뀌지 않는 참조 번호를 둔다. 결제 회사에 취소 사유와 함께 보내 두고,
-- 응답을 받지 못했을 때 결제 회사 쪽 기록에서 이 번호로 그 환불이 처리됐는지 찾는다.
-- 멱등키는 사람이 확인한 뒤 다시 시도시킬 때 새로 바뀔 수 있지만 참조 번호는 그대로다.
ALTER TABLE refunds ADD COLUMN reference text;
UPDATE refunds SET reference = idempotency_key;
ALTER TABLE refunds ALTER COLUMN reference SET NOT NULL;
ALTER TABLE refunds ADD CONSTRAINT refunds_reference_key UNIQUE (reference);
