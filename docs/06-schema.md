# 06. 테이블 구조 (DDL) — 첫 구현 목표용

- **작성일**: 2026-12-22
- **문서 상태**: Draft v0.4 (첫 구현 목표와 그 뒤에 더한 테이블). 실제 적용 파일은 `server/src/main/resources/db/migration/`
- **선행 문서**: `03-data-model.md` (논리 스키마), `04-decisions.md` (C-23 첫 구현 목표, C-26 ~ C-28), `05-scenario-data.md` 7장 (정답표)
- **범위**: "정답표 일곱 줄을 넣으면 1월 청구서가 22원으로 나온다"에 필요한 테이블만 다룹니다. 대상 DB는 PostgreSQL입니다.

## 1. 구조를 정하는 기준

| 번호 | 기준 | 이유 |
| --- | --- | --- |
| S-1 | 날짜 경계는 **UTC**로 자른다 ("1월 15일 0시", "1월 청구" 모두). | 고객이 어느 나라에 있든 한 기준으로 맞는다. 나중에 바꾸면 청구 월을 다시 계산해야 한다 (C-34) |
| S-2 | 집계 행에 요청 시각을 **시(hour) 단위**로 남기고, 단가는 **정시(00분)에만** 바뀐다. | 사용량을 세는 쪽이 단가표를 몰라도 나중에 그 시간의 단가를 붙일 수 있다 (C-35) |
| S-3 | 샤드 행의 꼬리표(`shard_id`)는 **큐 구역 번호**다. | 한 구역은 한 번에 워커 한 대만 읽으므로 같은 행을 두 워커가 동시에 고치지 않는다 |
| S-4 | 성공·실패 상태 필드는 `status`, 값은 `succeeded` / `failed`. | |
| S-5 | 책갈피 테이블은 `queue_offsets`. | |
| S-6 | 테이블 변경은 **Flyway**로 관리한다. | 번호가 붙은 SQL 파일을 순서대로 적용하므로 SQL을 직접 쓰는 방식(C-32)과 맞는다 |

함께 따라오는 선택입니다.

- **반올림 방식**: 원 단위 반올림(0.5 이상 올림). 정답표의 22.087은 어느 방식이든 22원입니다.
- **금액 저장**: 청구서에 반올림 전 금액과 청구액을 둘 다 저장합니다.
- **중복 방어 테이블**: 첫 목표에서는 파티션 없이 `event_id`를 기본 키로 둡니다. 날짜 파티션과 TTL은 양이 늘어나는 단계에서 붙입니다.
- **고객 참조 제약**: 이벤트마다 쓰는 테이블(`processed_events`, `usage_sharded`)에는 고객 테이블로의 외래 키를 걸지 않습니다. 모르는 고객의 이벤트 한 건이 큐 구역 전체를 멈추게 하지 않기 위해서입니다. 청구서에는 겁니다.
- **대사 상태**: 원본 보관과 대사를 붙이기 전까지 청구서의 대사 상태는 `NOT_CHECKED`입니다.

## 2. DDL

### 2.1 기준 정보

```sql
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
    effective_to      timestamptz,            -- NULL이면 끝이 정해지지 않음
    CHECK (effective_to IS NULL OR effective_to > effective_from),
    -- S-2: 단가는 정시에만 바뀐다
    CHECK (effective_from = date_trunc('hour', effective_from, 'UTC')),
    EXCLUDE USING gist (
        model WITH =,
        metric_type WITH =,
        tstzrange(effective_from, effective_to, '[)') WITH &&
    )
);

-- 청구 구간. CLOSED가 되면 그 구간의 집계와 청구서는 고치지 않는다.
CREATE TABLE billing_periods (
    period_id    text PRIMARY KEY,            -- 예: '2026-01'
    start_at     timestamptz NOT NULL,
    end_at       timestamptz NOT NULL,        -- 다음 달 1일 0시 (포함하지 않음)
    grace_until  timestamptz NOT NULL,
    status       text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLOSED')),
    closed_at    timestamptz
);
```

### 2.2 워커가 한 트랜잭션으로 쓰는 세 테이블

워커는 묶음 하나에 대해 아래 셋을 **트랜잭션 하나**로 씁니다(C-27).

```sql
-- S-5: 큐 구역별 책갈피. next_offset은 다음에 읽을 위치.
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
    status         text    NOT NULL CHECK (status IN ('succeeded', 'failed')),   -- S-4
    started_hour   timestamptz NOT NULL,   -- S-2: 요청 시각의 시 단위. 단가를 고르는 기준
    period_id      text    NOT NULL REFERENCES billing_periods (period_id),      -- 완료 시각이 속한 달. 청구 월
    ingested_date  date    NOT NULL,       -- 도착 날짜. 대사 구간
    shard_id       integer NOT NULL,       -- S-3: 큐 구역 번호
    amount         bigint  NOT NULL CHECK (amount >= 0),       -- 토큰 수
    event_count    bigint  NOT NULL CHECK (event_count >= 0),  -- 더해진 이벤트 수
    PRIMARY KEY (tenant_id, model, metric_type, status, started_hour, period_id, ingested_date, shard_id)
);
```

책갈피는 "내가 읽기 시작한 위치가 지금 책갈피와 같을 때만" 옮깁니다. 한 줄도 바뀌지 않으면 다른 워커가 이미 그 구간을 저장한 것이므로 트랜잭션 전체를 취소합니다(C-07).

```sql
UPDATE queue_offsets
   SET next_offset = :batch_end + 1, updated_at = now()
 WHERE topic = :topic AND partition_no = :partition_no
   AND next_offset = :batch_start;
```

### 2.3 청구서

```sql
CREATE TABLE invoices (
    invoice_id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id              text NOT NULL REFERENCES tenants (tenant_id),
    period_id              text NOT NULL REFERENCES billing_periods (period_id),
    exact_amount           numeric(30, 10) NOT NULL,   -- 반올림 전 금액
    total_amount           numeric(20, 0)  NOT NULL,   -- 마지막에 한 번 반올림한 청구액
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
    amount            numeric(30, 10) NOT NULL,        -- quantity × unit_price, 반올림하지 않음
    PRIMARY KEY (invoice_id, model, metric_type, price_version_id)
);
```

## 3. 정답표로 따라가 보기

`05-scenario-data.md` 7장의 일곱 줄이 이 구조에서 어떻게 되는지입니다.

| 번호 | 일어나는 일 |
| --- | --- |
| 1, 4, 6 | `status = 'succeeded'`, `period_id = '2026-01'` 행에 입력과 출력 토큰이 각각 더해짐 |
| 2 | `started_hour`가 1월 14일 23시라서 인상 전 단가와 맞음. `ingested_date`는 1월 15일 |
| 3 | `processed_events`에 같은 `event_id`가 이미 있어 더해지지 않음 |
| 5 | `status = 'failed'` 행에 기록됨. 금액 계산에서 빠짐 |
| 7 | `period_id = '2026-02'` 행에 들어가 1월 청구에서 빠지고, `started_hour`는 1월 31일 23시라서 1월 단가와 맞음 |

1월 청구액은 아래 계산으로 나옵니다.

```sql
SELECT sum(u.amount * p.unit_price) AS exact_amount            -- 22.087
  FROM usage_sharded u
  JOIN price_versions p
    ON p.model = u.model
   AND p.metric_type = u.metric_type
   AND u.started_hour >= p.effective_from
   AND (p.effective_to IS NULL OR u.started_hour < p.effective_to)
 WHERE u.tenant_id = :tenant_id
   AND u.period_id = '2026-01'
   AND u.status = 'succeeded';
```

## 4. 첫 목표 뒤에 더한 것

| 적용 파일 | 내용 |
| --- | --- |
| `V2` | `queue_offsets`에 반영 건수와 중복 건수를 더함. 책갈피와 같은 트랜잭션에서 오른다 |
| `V3` | `reconciliation_runs`, `reconciliation_diffs`: 도착 날짜별 대사 결과와 어긋난 곳 |
| `V4` | `usage_sharded.billing_period_id`: 청구에 실리는 달. 사용한 달(`period_id`)이 이미 마감됐으면 다음 열린 달이 들어간다. `invoice_lines.usage_period_id`: 이월된 줄을 구분 |
| `V5` | `payments`(청구서 한 장에 한 건), `billing_adjustments`(번복. `event_id`에 UNIQUE), `refunds`(멱등키에 UNIQUE, 상태 `REQUESTED` `SUCCEEDED` `FAILED` `NEEDS_ATTENTION`), `processed_events.billing_period_id` |
| `V6` | `payment_invoices`(결제 한 건이 받은 청구서와 그 금액). `payments`는 청구서가 아니라 고객에 묶이고 주문 번호(`order_id`, UNIQUE)를 갖는다. 상태는 `REQUESTED` `CONFIRMING` `PAID` `FAILED` `SUPERSEDED` `NEEDS_ATTENTION`. 끝나지 않은 결제는 고객마다 하나만 있도록 부분 UNIQUE 인덱스를 둔다. `refunds.reference`: 환불마다 바뀌지 않는 참조 번호 |
| `V7` | `queue_offsets.baseline_offset`: 시연용 완전 초기화가 적어 두는 기준점. 화면의 접수 건수와 보관 건수는 이 위치 뒤의 것만 센다. 평소에는 0 |

번복과 환불 뒤에도 `usage_sharded`, `invoices`, `invoice_lines`의 행은 바뀌지 않습니다. 고객이 최종으로 내야 맞는 금액은 아래처럼 구합니다.

```sql
SELECT round(i.exact_amount - coalesce(sum(a.exact_amount), 0)) AS adjusted_total
  FROM invoices i
  LEFT JOIN billing_adjustments a USING (invoice_id)
 WHERE i.invoice_id = :invoice_id
 GROUP BY i.invoice_id;
```

## 5. 아직 미루는 테이블

| 테이블 | 붙이는 시점 |
| --- | --- |
| `usage_rollup_hourly`, `usage_rollup_daily` | 행이 많아져 조회가 느려지는 단계. 첫 목표는 `usage_sharded`에서 바로 계산 |
| `dead_letter_events` | 깨진 이벤트와 재전송 실패를 넣는 단계 |
