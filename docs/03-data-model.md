# 03. 사용량 기반 과금 시스템 3차 기획 — 데이터 모델 및 운영 정책

- **작성일**: 2026-12-22
- **문서 상태**: Draft v0.6 (이벤트 JSON 스키마, 저장소 역할 분담, RDB 테이블 구조, 무중단 일 마감 및 TTL 정책. 확정 결정 C-01, C-05, C-12~C-15, C-22, C-25~C-28 반영, 이유는 `Qurious_04.md`)
- **선행 문서**: `01-ingestion.md` (수집·완충·멱등성·Offset 복구), `02-aggregation-billing.md` (집계·Hot Tenant·롤업·지연 이벤트·대사·DLQ·Rating)

## 1. 수집 API 이벤트 JSON 스키마 (v1)

수집 계층의 이벤트 페이로드는 1건당 **약 500 Bytes ~ 1 KB 이내**를 유지하도록 과금과 감사에 필수적인 메타데이터만 담습니다.

```json
{
  "schema_version": "v1",
  "event_id": "evt_01JFQ8X9K2M4N6P8R0T2V4W6Y8",
  "tenant_id": "tenant_00123",
  "model": "4-hydrogen",
  "usage": {
    "input_tokens": 1240,
    "output_tokens": 480
  },
  "started_at": "2026-01-31T23:59:58.120Z",
  "completed_at": "2026-02-01T00:00:02.450Z",
  "ip_hash": "sha256:9f86d081884c7d659a2feaa0c55ad015..."
}
```

### 필드 정의

| 필드명 | 타입 | 생성 주체 | 역할 및 설계 기준 |
| --- | --- | --- | --- |
| `schema_version` | string | 게이트웨이 (서버 측) | 스키마 진화 시 하위 호환성 유지 (`v1`, `v2` 등) |
| `event_id` | string | 서버 측 (게이트웨이 생성안 검토 중) | 멱등성 키 (전역 고유 ID, UUID/ULID). 큐 구역을 나누는 기준 |
| `tenant_id` | string | 게이트웨이 (서버 측) | 과금 대상 고객(조직/유저) 식별자 |
| `model` | string | 게이트웨이 (서버 측) | 과금 대상 리소스/모델 종류 (예: `neon`, `4-hydrogen`), Rating 단가 매칭 키 |
| `usage` | object | 게이트웨이 (서버 측) | 단가가 다른 항목(`input_tokens`, `output_tokens` 등)을 확장 가능하게 분리 수용 |
| `started_at` | timestamp (UTC) | 게이트웨이 (서버 측) | **단가 기준 시각**. 게이트웨이가 요청을 받은 시점. 이 시각이 속한 단가 버전으로 금액을 계산 |
| `completed_at` | timestamp (UTC) | 게이트웨이 (서버 측) | **청구 월 귀속 기준 시각**. 경계 시각(23:59:58→00:00:02) 요청은 사용량이 최종 확정된 완료 시점의 달로 귀속. 단가는 이 시각이 아니라 `started_at`으로 정함 |
| 상태 필드 (이름 미정) | string | 게이트웨이 (서버 측) | 호출의 성공·실패 표시. 실패한 호출은 기록과 대사에 포함하되 금액은 0. 출력 토큰이 0이라고 실패로 단정하지 않기 위해 따로 둠. 위 JSON 예시에는 아직 넣지 않음 |
| `ip_hash` | string | 게이트웨이 / 수집 서버 | 원본 IP 대신 단방향 해시값만 저장하여 부정 사용 추적과 개인정보 보호를 병행 |
| `ingested_at` | timestamp (UTC) | **수집 서버 자동 부여** | 서버 도착 시각. `completed_at`과 비교해 지연 이벤트 및 마감 유예 여부를 판정 |

**생성 주체 원칙**: 시각을 비롯한 모든 값은 서버에서만 결정합니다. 고객 쪽 화면(클라이언트)은 아무것도 결정하지 않습니다.

**시각의 세 가지 쓰임**: 단가는 `started_at`(요청 시각), 청구할 달은 `completed_at`(완료 시각), 대사 구간은 `ingested_at`(도착 날짜)으로 정합니다. 예를 들어 1월 31일에 요청해 2월 1일에 끝난 호출은 1월 단가로 계산되어 2월 청구서에 실립니다.

```mermaid
flowchart TD
    E["이벤트 1건"] --> S["started_at (요청 시각)"]
    E --> C["completed_at (완료 시각)"]
    E --> I["ingested_at (도착 시각)"]
    S --> S2["어느 단가를 적용할지"]
    C --> C2["어느 달 청구서에 실을지"]
    I --> I2["어느 날짜의 대사에 넣을지"]
```

### 의도적으로 제외한 필드 (Exclusion Decision)

- **제외 대상**: 유저가 보낸 요청 원문(Prompt) 및 모델이 반환한 응답 원문(Response)
- **제외 사유**:
    1. **트래픽 폭발 방지**: 원문이 포함되면 이벤트 1건이 10~100 KB로 커져 200 MB/s 설계 가정이 초당 2~20 GB로 붕괴합니다.
    1. **개인정보(PII) 및 보안 격리**: 회계·감사 목적으로 장기 보관되는 과금 원장(파일 버킷)에 민감한 대화 원문이 섞이면 법적·보안 리스크가 폭증합니다.
    1. **관심사 분리**: 과금 시스템은 사용량과 시점만 알면 되며, 대화 로깅은 완전히 별도 파이프라인으로 분리합니다.

## 2. 저장소 계층별 역할 분담

전체 시스템에 단일 저장소만 고집하지 않고, 각 저장소가 가장 잘하는 영역에 역할을 분담합니다.

| 계층 | 저장소 유형 | 핵심 역할 | 설계 이유 |
| --- | --- | --- | --- |
| 완충·전달 | Durable Queue (Kafka) | 200 MB/s 스파이크 흡수, Offset 관리, 다중 복제 | 순차 쓰기(Append-only) + 복제로 `fsync` 병목 없이 유실 방지 |
| 원본 아카이브 | File Bucket / Object Storage (데이터 레이크). 로컬 실행에서는 폴더를 쓰고, 바꿔 끼울 수 있게 분리 | 월 260억 건 가공 전 Raw 이벤트 장기 보관 (단일 진실의 원천) | 초대용량 저비용 Key-Value 구조(`raw/YYYY/MM/DD/hour=HH/part-NNN.jsonl.gz`), 일/월 대사 시 날짜 경로별 고속 스캔 |
| 고속 작업대 | 워커 프로세스 메모리 (별도 메모리 서버 없음) | 워커 사전 집계, 묶음 단위 적용 | DB 쓰기 횟수 절감 (장애 시 휘발 전제, 책갈피 다음부터 큐를 다시 읽어 복구). Redis는 쓰지 않음 |
| 정산 원장 | 관계형 DB (PostgreSQL) | 중복 검사(TTL 파티션), 집계/롤업, 책갈피, 단가 버전, 마감, 보정, 청구서 | **① ACID 트랜잭션**, **② DB 엔진 레벨 `UNIQUE` 제약**, **③ 다중 테이블 `JOIN` 및 고정소수점(`NUMERIC`) 정확 연산** |

## 3. RDB 핵심 테이블 구조 (논리 스키마)

월 260억 건의 원본 로그는 파일 버킷에 두고, RDB에는 **정산·집계·멱등성·격리**에 필요한 핵심 테이블만 배치합니다.

```mermaid
erDiagram
    tenants ||--o{ usage_sharded : "records"
    tenants ||--o{ usage_rollup_hourly : "aggregates"
    tenants ||--o{ usage_rollup_daily : "aggregates"
    tenants ||--o{ billing_adjustments : "adjusts"
    tenants ||--o{ invoices : "billed_to"
    billing_periods ||--o{ billing_adjustments : "belongs_to"
    billing_periods ||--o{ invoices : "closes"
    price_versions ||--o{ invoices : "rates"
```

### 테이블별 역할 및 핵심 컬럼

| 테이블명 | 역할 | 핵심 컬럼 (논리 정의) | 설계 포인트 |
| --- | --- | --- | --- |
| `tenants` | 고객(조직/유저) 기준 정보 | `tenant_id (PK)`, `plan_id`, `status`, `created_at` | 과금 대상 및 요금제 소속 관리 |
| `processed_events` | `event_id` 멱등성 방어선 | `(tenant_id, event_id) UNIQUE`, `ingested_date`, `created_at` | **날짜별 파티셔닝** 적용; 48~72시간 경과 파티션은 매일 `DROP` |
| `usage_sharded` | 워커 사전 집계 적재 (Hot Tenant 대응) | `tenant_id`, `model`, `metric_type`, `bucket_minute`, `shard_id`, `amount`, `compacted_at` | Hot Tenant 락 경합 방지를 위해 `shard_id` 꼬리표 부여 후 고속 적재. 단가를 고르려면 요청 시각 구간이, 청구할 달을 정하려면 완료 시각의 달이 함께 남아야 함 (컬럼 구성은 물리 DDL에서 확정) |
| 책갈피 테이블 (이름 미정) | 큐 구역별로 어디까지 저장했는지 기록 | 큐 구역 번호, 저장을 끝낸 Offset | 묶음의 합계와 **같은 트랜잭션**으로 갱신. 위치가 맞지 않는 저장은 거절 |
| `usage_rollup_hourly` / `usage_rollup_daily` | 시간·일별 롤업 집계 | `(tenant_id, model, metric_type, bucket_time) UNIQUE`, `total_amount` | 롤업 배치가 `usage_sharded`의 꼬리표를 떼고 ACID 트랜잭션으로 병합; 월간 조회 최적화 |
| `price_versions` | 시간 경계 단가 버전 | `price_version_id`, `model`, `metric_type`, `unit_price (NUMERIC)`, `effective_from`, `effective_to` | 스키마 변경 없이 단가 인상·변경 대응; `started_at`(요청 시각) 구간 매칭용 |
| `billing_periods` | 청구 구간 상태 관리 | period_id (예: 2026-01), `start_at`, `end_at`, `grace_until`, `status (OPEN / CLOSED)` | `CLOSED` 전환 이후 해당 구간 원장 수정(`UPDATE`) 전면 금지 |
| `billing_adjustments` | 이월 보정, 대사 보정, 초과 청구 차감 | `adjustment_id`, `tenant_id`, `target_period_id`, `source_occurred_at`, `amount (NUMERIC)`, `reason` | 마감 이후 도착한 지연 이벤트나 대사 오차 보정 내역 기록 (감사 추적). 초과 청구 번복도 기존 숫자를 고치지 않고 여기에 차감 기록을 추가 |
| `invoices` | 최종 발행 청구서 (불변) | `invoice_id`, `tenant_id`, `period_id`, `total_amount (NUMERIC)`, `reconciliation_status`, `issued_at` | 대사 오차 0 및 미처리 DLQ 0건 확인 후 발행 |
| `dead_letter_events` | 깨진 이벤트 격리함 (DLQ) 및 게이트웨이 재전송 실패분 보관 | `dlq_id`, `raw_payload`, `error_type`, `retry_count`, `status (PENDING / INVALID / REPLAYED)` | Poison Pill 격리; 세 번 재시도에 실패한 재전송분도 사람이 조회할 수 있도록 같은 테이블에 보관; `PENDING = 0`이 청구 마감 필수 조건 |

## 4. 무중단 일 마감 및 event_id TTL 운영 정책

은행의 전통적인 자정 점검(서비스 중단 후 일괄 정산)과 달리, 24시간 글로벌 API 과금 시스템은 **서비스 중단 없이(Zero-Downtime)** 매일 정산과 파티션 정리를 수행합니다.

### 무중단 일 마감 흐름 (매일 자정 배치)

1. **실시간 유입 무중단**: 자정이 넘어가도 수집 API와 큐는 1초의 중단 없이 새 날짜(`D`) 파티션과 새 파일 버킷 경로(`raw/YYYY/MM/DD/...`)로 이벤트를 계속 적재합니다.
1. **전일 데이터 정적 대사**: 자정 배치는 이미 쓰기가 끝난 전일(`D-1`) 파일 버킷 경로와 `usage_rollup_daily(D-1)`만 Read-only로 대조(Reconciliation)하여 일별 정합성을 조기 검증합니다. (월말에 한꺼번에 오차가 터지는 것을 방지)
1. **Sliding Window TTL 기반 파티션 `DROP` (48~72시간 유지)**:
    - 전일 밤 23:59에 발생한 요청이 다음 날 새벽 00:05에 중복 재전송되는 자정 경계 케이스를 방어하기 위해 `processed_events`는 최소 **최근 2~3일(48~72시간) 치 날짜 파티션**을 유지합니다.
    - 매일 자정, 3일이 지난 과거 날짜 파티션(`processed_events_D-3`)만 `DELETE`가 아닌 **`DROP PARTITION`**으로 0.01초 내에 디스크에서 즉시 제거하여 DB 부하 없이 테이블 크기를 일정하게 유지합니다.

## 5. 3차 추가 검증 시나리오 (V-11 ~ V-13)

| 시나리오 ID | 테스트 / 엣지 케이스 주입 내용 | 기대 결과 (Pass 기준) |
| --- | --- | --- |
| V-11 | `started_at: 23:59:58`, `completed_at: 00:00:03`인 자정 경계 이벤트 주입 | 청구 월은 `completed_at`에 따라 다음 날/다음 달 구간으로 일관되게 귀속되고, 단가는 `started_at` 시점의 것이 적용됨 |
| V-12 | 일 마감 대사 배치 및 `D-3` 파티션 `DROP` 실행 중 200 MB/s 트래픽 지속 주입 | 수집 API 중단 0초, 락 대기 없음, 누락 건수 0건 |
| V-13 | 1월 14일 23:59 이벤트를 1월 15일 00:05에 중복 재전송 | 48~72시간 Sliding Window TTL 내 `processed_events` 파티션에서 중복 정확히 차단 |

## 6. 다음 단계 (구현 준비)

언어 독립적인 아키텍처 및 데이터 모델 뼈대(`01 ~ 03 문서`)가 완성되었습니다. 다음 단계에서는 실제 구현과 검증 하네스 구축을 위해 아래 항목을 결정합니다.

- **주력 언어 및 인프라 스택 (확정)**: 서버는 Java 25 + Spring Boot, 큐는 Kafka, RDB는 PostgreSQL, 화면은 React + TypeScript + Vite, 실행은 Docker. DB 접근은 SQL을 직접 작성(Spring JdbcClient). 원본 저장소는 바꿔 끼울 수 있게 분리하고 배포에서는 Object Storage, 로컬 실행에서는 폴더를 사용. 설계와 구현의 기준은 실제 배포 환경
- **물리 DDL 및 인덱스 설계**: 선정한 RDB 기준 파티셔닝 및 복합 인덱스 SQL 작성
- **M1 ~ M4 단계별 구현 및 V-01 ~ V-13 자동화 장애 검증 실행**
