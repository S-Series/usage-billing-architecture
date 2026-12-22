-- 대사 결과. 도착 날짜 하나를 원본 보관소와 집계에서 따로 더해 비교한 기록 (C-10).
CREATE TABLE reconciliation_runs (
    run_id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ingested_date   date   NOT NULL,
    status          text   NOT NULL CHECK (status IN ('MATCHED', 'MISMATCHED')),
    archive_events  bigint NOT NULL,   -- 원본에서 event_id 중복을 빼고 센 건수
    db_events       bigint NOT NULL,
    archive_tokens  numeric(30, 0) NOT NULL,
    db_tokens       numeric(30, 0) NOT NULL,
    diff_count      integer NOT NULL,  -- 어긋난 집계 키의 수
    checked_at      timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX reconciliation_runs_by_date ON reconciliation_runs (ingested_date, run_id DESC);

-- 어긋난 곳. 어느 고객의 어느 시간대가 얼마나 다른지 남긴다. 많으면 앞의 일부만 남긴다.
CREATE TABLE reconciliation_diffs (
    run_id          bigint NOT NULL REFERENCES reconciliation_runs (run_id),
    tenant_id       text   NOT NULL,
    model           text   NOT NULL,
    metric_type     text   NOT NULL,
    status          text   NOT NULL,
    started_hour    timestamptz NOT NULL,
    period_id       text   NOT NULL,
    archive_amount  bigint NOT NULL,
    db_amount       bigint NOT NULL,
    archive_events  bigint NOT NULL,
    db_events       bigint NOT NULL
);

CREATE INDEX reconciliation_diffs_by_run ON reconciliation_diffs (run_id);
