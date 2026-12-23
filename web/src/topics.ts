/**
 * 처리 주제별 설명. 내용은 docs/04-decisions.md의 확정 결정(C-번호)과 server/의 실제 코드에 근거한다.
 * 아직 만들지 않은 것은 limits에만 적는다.
 */
export interface Decision {
  /** 무엇을 정했는지 */
  what: string;
  /** 왜 그렇게 정했는지 */
  why: string;
  /** 결정 번호 */
  ref?: string;
}

export interface Topic {
  slug: string;
  title: string;
  /** 구조도의 어느 단계인지 */
  stage: string;
  /** 한 줄 요약 */
  lead: string;
  /** 풀어야 했던 문제 */
  problem: string[];
  decisions: Decision[];
  /** 검토했지만 택하지 않은 방법 */
  rejected?: { what: string; why: string }[];
  /** 처리 순서. 위에서 아래로 그린다. */
  steps: { title: string; detail: string }[];
  code?: { caption: string; file: string; text: string };
  /** 실제로 확인한 방법 */
  verified: string[];
  /** 아직 만들지 않았거나 알려진 한계 */
  limits: string[];
}

export const topics: Topic[] = [
  {
    slug: "intake",
    title: "접수와 큐",
    stage: "수집 서버, 큐",
    lead: "받는 일과 세는 일을 큐로 나눠, 몰릴 때에도 접수 확인은 빨리 돌려준다.",
    problem: [
      "LLM 호출은 작은 이벤트가 한꺼번에 몰린다. 과금 때문에 호출 서비스의 응답이 늦어지면 안 된다.",
      "받았다고 답한 이벤트는 하나도 잃으면 안 된다. 잃으면 청구에서 빠진다.",
    ],
    decisions: [
      {
        what: "접수는 큐에 넣는 것까지만 한다. 집계는 워커가 뒤에서 한다.",
        why: "접수 확인은 피크에도 1초 안에 돌려줘야 하지만, 집계는 15분쯤 늦어도 괜찮다. 몰린 만큼은 큐에 쌓였다가 뒤에 따라잡는다.",
        ref: "C-31, C-09",
      },
      {
        what: "도착 시각은 서버가 붙인다.",
        why: "과금 기준 값을 보내는 쪽이 정하면 시계 오차나 조작이 그대로 청구에 들어간다.",
        ref: "C-01",
      },
      {
        what: "큐 구역은 event_id로 나눈다.",
        why: "이벤트가 구역에 고르게 퍼지고, 같은 event_id의 재전송은 늘 같은 구역으로 간다.",
        ref: "C-28",
      },
      {
        what: "큐가 받았다고 확인한 뒤에만 접수됐다고 답한다.",
        why: "확인 전에 답하면, 큐에 들어가지 못한 이벤트를 보낸 쪽은 받은 줄 알고 다시 보내지 않는다.",
      },
    ],
    rejected: [
      {
        what: "고객 ID로 구역 나누기",
        why: "대형 고객 한 곳의 트래픽이 한 구역과 한 워커에 몰린다.",
      },
    ],
    steps: [
      { title: "게이트웨이가 이벤트를 보낸다", detail: "POST /v1/events. 호출 한 건이 이벤트 한 건이다." },
      { title: "서버가 도착 시각을 붙인다", detail: "ingested_at. 대사를 자르는 기준 날짜가 된다." },
      { title: "event_id를 키로 큐에 넣는다", detail: "Kafka, 기본 10개 구역. 큐가 모두 받았다고 확인할 때까지 기다린다(acks=all)." },
      { title: "1초 안에 확인되면 202로 답한다", detail: "확인되지 않으면 503과 not_accepted를 돌려준다. 보낸 쪽이 같은 event_id로 다시 보내야 한다." },
    ],
    code: {
      caption: "접수: 도착 시각을 붙이고 event_id를 키로 큐에 보낸다",
      file: "server/.../ingest/IngestService.java",
      text: `public CompletableFuture<Boolean> acceptAsync(UsageEvent incoming) {
    // 도착 시각은 서버가 붙인다.
    UsageEvent event = incoming.withIngestedAt(clock.instant());
    String payload = json.writeValueAsString(event);
    // 키가 event_id라서 큐 구역은 event_id로 고르게 나뉘고,
    // 같은 event_id는 늘 같은 구역으로 간다.
    return kafka.send(props.topic(), event.eventId(), payload)
                .handle((result, error) -> error == null);
}`,
    },
    verified: [
      "정답표 일곱 줄을 수집 경로로 넣어 청구서까지 확인하는 시험(AnswerTableTest).",
      "첫 화면의 대량 전송으로 1천 건에서 100만 건까지 보내 접수 건수와 반영 건수가 같아지는 것을 확인.",
    ],
    limits: [
      "게이트웨이의 재전송(1초, 2초, 4초 간격, C-02)은 아직 만들지 않았다. 지금은 접수되지 않았다는 답만 돌려준다.",
      "깨진 이벤트 격리는 아직 만들지 않았다. 워커는 읽지 못한 이벤트를 기록만 남기고 지나간다.",
      "큐의 보관 기간에 상한을 두지 않았다.",
    ],
  },
  {
    slug: "dedupe",
    title: "중복 방지",
    stage: "워커, PostgreSQL",
    lead: "같은 event_id는 몇 번 오든 한 번만 더한다. 마지막 판정은 DB가 한다.",
    problem: [
      "접수 확인을 못 받은 쪽은 같은 이벤트를 다시 보낸다. 워커가 죽었다 살아나면 같은 구간을 다시 읽는다.",
      "그대로 더하면 같은 호출이 두 번 청구된다.",
    ],
    decisions: [
      {
        what: "중복 판별 기준은 event_id다.",
        why: "다시 보내도 변하지 않는 값이어야 한다.",
        ref: "C-04",
      },
      {
        what: "최종 방어선은 DB의 processed_events다. 집계와 같은 트랜잭션에서 기록한다.",
        why: "event_id 기록과 더하기가 함께 반영되거나 함께 취소되므로, 기록만 남고 더하기가 빠지거나 그 반대가 되는 일이 없다.",
        ref: "C-27",
      },
      {
        what: "워커는 최근 1분 동안 처리한 event_id를 기억해 곧바로 온 재전송을 먼저 걸러낸다.",
        why: "대부분의 재전송은 곧바로 온다. DB까지 가기 전에 걸러 쓰기를 줄인다. 같은 event_id는 늘 같은 구역으로 오므로 그 구역을 맡은 워커의 기억으로 충분하다.",
        ref: "C-29, C-28",
      },
    ],
    steps: [
      { title: "워커가 구역에서 묶음을 읽는다", detail: "최대 2,000건 또는 200ms." },
      { title: "기억에 있는 event_id는 버린다", detail: "같은 묶음 안에 이미 있거나 최근 1분 안에 저장한 것." },
      { title: "event_id를 DB에 넣어 본다", detail: "INSERT ... ON CONFLICT DO NOTHING RETURNING. 이미 있던 것은 돌아오지 않는다." },
      { title: "돌아온 event_id의 이벤트만 더한다", detail: "나머지는 중복 건수로만 센다. 첫 화면의 중복 건수가 이 값이다." },
    ],
    code: {
      caption: "새 이벤트만 가려내기",
      file: "server/.../worker/BatchWriter.java",
      text: `INSERT INTO processed_events (event_id, tenant_id, ingested_at, billing_period_id)
SELECT t.event_id, t.tenant_id, t.ingested_at::timestamptz, t.billing_period_id
  FROM unnest(CAST(:ids AS text[]), CAST(:tenants AS text[]),
              CAST(:ingested AS text[]), CAST(:billing AS text[]))
       AS t (event_id, tenant_id, ingested_at, billing_period_id)
ON CONFLICT (event_id) DO NOTHING
RETURNING event_id`,
    },
    verified: [
      "정답표 3번은 2번의 재전송이다. 청구서에 한 번만 들어가는 것을 확인(AnswerTableTest).",
      "같은 묶음을 두 번 저장해도 합계가 한 번만 늘어나는 것을 확인(BatchWriterTest).",
    ],
    limits: [
      "event_id가 다르면 같은 호출이어도 거르지 못한다. 그런 경우는 마감 뒤에 번복으로 바로잡는다.",
      "한참 뒤의 재전송을 게이트웨이가 먼저 조회해 막는 것(C-03)은 게이트웨이 재전송과 함께 아직 만들지 않았다. 그런 재전송도 DB의 방어선에서는 걸러진다.",
    ],
  },
  {
    slug: "failover",
    title: "워커 장애와 인계",
    stage: "워커",
    lead: "합계와 책갈피를 한 트랜잭션으로 저장해, 워커가 어디서 죽어도 빠지거나 두 번 더해지지 않는다.",
    problem: [
      "워커가 저장 직전에 죽으면 읽은 이벤트가 빠질 수 있고, 저장 도중에 죽으면 일부만 반영될 수 있다.",
      "죽은 줄 알고 구역을 넘겼는데 그 워커가 늦게 돌아와 들고 있던 묶음을 저장하면 두 번 더해진다.",
    ],
    decisions: [
      {
        what: "묶음의 합계와 책갈피를 DB 트랜잭션 하나로 저장한다. 책갈피는 큐가 아니라 합계와 같은 DB에 둔다.",
        why: "\"합계는 저장됐는데 책갈피는 안 옮겨진\" 상태가 없어진다. 다시 읽어서 생기는 중복이 생기지 않는다.",
        ref: "C-27",
      },
      {
        what: "묶음은 다 모아서 한 번에 적용한다. 묶음 안에는 책갈피를 두지 않는다.",
        why: "묶음 안의 처리는 순서가 없어서 중간 위치가 뜻을 갖지 못한다.",
        ref: "C-06",
      },
      {
        what: "저장하려는 워커가 알고 있던 책갈피 위치가 DB와 다르면 거절한다.",
        why: "늦게 돌아온 워커가 이미 다른 워커가 저장한 구간을 또 저장하지 못하게 한다.",
        ref: "C-07",
      },
      {
        what: "재시작했거나 구역을 새로 맡은 워커는 큐에 남은 이벤트를 다시 읽어 최근 event_id의 기억을 되살린다.",
        why: "워커의 기억은 언제든 다시 만들 수 있는 값으로만 채운다. 진짜 기록은 큐와 DB에 있다. 되살려 두면 넘겨받은 직후의 재전송도 DB까지 가지 않고 걸러진다.",
        ref: "C-08",
      },
    ],
    steps: [
      { title: "구역을 배정받는다", detail: "DB에서 그 구역의 책갈피를 읽어 그 위치부터 읽는다. 큐가 기억하는 위치는 쓰지 않는다." },
      { title: "최근 기억을 되살린다", detail: "책갈피 앞의 이벤트 가운데 최근 1분 안에 큐에 들어온 것을 따로 다시 읽어 event_id만 기억한다. 집계는 건드리지 않는다." },
      { title: "묶음을 모은다", detail: "읽기 시작한 위치를 함께 기억한다." },
      { title: "트랜잭션을 열고 책갈피를 조건부로 옮긴다", detail: "DB의 위치가 내가 읽기 시작한 위치와 같을 때만 옮겨진다. 0행이면 전부 취소한다." },
      { title: "event_id를 기록하고 합계를 더한 뒤 커밋한다", detail: "셋이 함께 반영된다." },
      { title: "워커가 죽으면 큐가 구역을 넘긴다", detail: "응답이 10초 끊기면 남은 워커가 맡고, DB의 책갈피부터 다시 읽는다. 커밋되지 않은 묶음은 다시 읽히고 커밋된 묶음은 다시 읽히지 않는다." },
      { title: "거절당한 워커는 DB의 위치를 따른다", detail: "들고 있던 묶음을 버리고 DB의 책갈피로 옮겨 다시 읽는다." },
    ],
    code: {
      caption: "책갈피를 조건부로 옮기기. 0행이면 묶음 전체를 취소한다",
      file: "server/.../worker/BatchWriter.java",
      text: `UPDATE queue_offsets
   SET next_offset = :next, updated_at = now()
 WHERE topic = :topic AND partition_no = :partition
   AND next_offset = :expected`,
    },
    verified: [
      "워커를 별도 프로세스로 띄워 저장 직전과 저장 트랜잭션 도중에 강제 종료한 뒤 되살려, 합계가 정확히 한 번씩만 더해지는 것을 확인(WorkerCrashRecoveryTest).",
      "워커 한 대를 큐에 알리지 않고 멈춘 뒤 남은 워커가 이어받는 것을 확인(WorkerTakeoverTest). 첫 화면의 \"워커 N 죽이기\"로도 볼 수 있다.",
    ],
    limits: [
      "기억을 되살리는 동안(길어도 10초) 그 워커는 새 이벤트를 읽지 않는다. 되살리지 못하면 기록만 남기고 빈 기억으로 시작하며, 그동안의 재전송은 DB의 방어선이 막는다.",
      "구역을 넘기기까지 기본 10초가 걸린다. 그동안 그 구역의 이벤트는 큐에서 기다린다.",
    ],
  },
  {
    slug: "aggregation",
    title: "집계와 병목",
    stage: "워커, PostgreSQL",
    lead: "묶어서 한 번에 더하고, 합계 행을 구역별로 나눠 워커끼리 같은 행에서 기다리지 않게 한다.",
    problem: [
      "이벤트마다 DB에 한 번씩 쓰면 쓰기 횟수가 유입량을 따라간다.",
      "대형 고객 한 곳의 합계 행 하나에 모든 워커가 더하려 하면 그 행의 잠금에서 줄을 선다.",
    ],
    decisions: [
      {
        what: "묶음을 워커 메모리에서 먼저 합친 뒤 DB에는 합친 값만 더한다.",
        why: "묶음 2,000건이 몇 행의 더하기로 줄어든다.",
        ref: "C-06",
      },
      {
        what: "합계 행을 큐 구역 번호(shard_id)로 나눠 두고, 읽을 때 합친다.",
        why: "한 구역은 한 워커만 맡으므로 워커끼리 같은 행을 건드리지 않는다. 덧셈은 순서와 상관없어서 나눠 더한 뒤 합쳐도 값이 같다.",
        ref: "C-28",
      },
      {
        what: "집계에는 요청 시각을 시 단위로 남긴다. 단가는 정시에만 바뀐다.",
        why: "사용량을 세는 쪽이 단가표를 몰라도 된다. 세는 일과 금액 계산을 나눈다.",
        ref: "C-35",
      },
      {
        what: "SQL을 직접 쓴다.",
        why: "더하기 갱신, 조건부 책갈피 갱신, 한 트랜잭션의 범위가 SQL 그대로 보여야 한다.",
        ref: "C-32",
      },
    ],
    rejected: [
      {
        what: "Redis에 먼저 더하고 DB로 옮기기",
        why: "덧셈은 나눠 더한 행을 DB에서 합치면 되고, 워커 메모리만으로 DB 쓰기가 줄어든다. Redis를 두면 일부만 반영되는 문제가 한 단계 더 생긴다.",
      },
    ],
    steps: [
      { title: "새 이벤트만 남긴다", detail: "중복 방지를 통과한 이벤트." },
      { title: "키별로 메모리에서 합친다", detail: "고객, 모델, 토큰 종류, 성공 여부, 요청 시(시 단위), 쓴 달, 청구할 달, 도착 날짜." },
      { title: "구역 번호를 붙여 더한다", detail: "usage_sharded에 있으면 더하고 없으면 만든다." },
      { title: "읽을 때 합친다", detail: "청구와 화면은 구역별 행을 SUM으로 합쳐 읽는다." },
    ],
    code: {
      caption: "구역별 행에 더하기",
      file: "server/.../worker/BatchWriter.java",
      text: `INSERT INTO usage_sharded (tenant_id, model, metric_type, status, started_hour, period_id,
                           billing_period_id, ingested_date, shard_id, amount, event_count)
VALUES (:tenant, :model, :metric, :status, :startedHour, :period, :billingPeriod, :ingestedDate,
        :shard, :amount, :count)
ON CONFLICT (tenant_id, model, metric_type, status, started_hour, period_id, billing_period_id,
             ingested_date, shard_id)
DO UPDATE SET amount = usage_sharded.amount + EXCLUDED.amount,
              event_count = usage_sharded.event_count + EXCLUDED.event_count`,
    },
    verified: [
      "개발 PC 한 대(8코어, 서버와 큐와 DB가 함께 있음)에서 30만 건을 보냈을 때 워커 1대는 초당 약 9,900건, 3대는 약 17,900건, 5대는 약 21,400건을 처리했다.",
      "처리 중 DB의 잠금 대기는 없었다. DB의 CPU 사용은 워커 수를 따라 약 0.7, 2.2, 3.6코어로 늘었다.",
    ],
    limits: [
      "워커를 늘린 만큼 빨라지지는 않았다. 한 PC의 CPU를 보내는 쪽, 워커, DB가 나눠 쓰는 측정이다.",
      "목표로 둔 워커 전체 처리량 60 MB/s(C-31)는 측정으로 확인하지 않았다.",
    ],
  },
  {
    slug: "reconcile",
    title: "원본 대사",
    stage: "원본 보관과 대사",
    lead: "집계와 다른 경로로 원본을 쌓아 두고, 두 경로로 따로 더한 값을 비교한다.",
    problem: [
      "집계가 틀려도 집계만 봐서는 알 수 없다. \"보낸 양 = 처리한 양 = 청구한 양\"을 확인할 정답지가 필요하다.",
      "같은 코드로 만든 두 값은 같은 곳에서 같이 틀린다.",
    ],
    decisions: [
      {
        what: "원본 보관은 워커와 코드도 책갈피도 나눈다.",
        why: "한쪽이 틀려도 다른 쪽이 같이 틀리지 않게 한다.",
      },
      {
        what: "대사는 이벤트가 도착한 날짜로 자른다.",
        why: "도착 날짜는 한번 정해지면 바뀌지 않는다.",
        ref: "C-10",
      },
      {
        what: "금액은 원본과 단가표만으로 다시 계산하는 별도의 단순한 코드로 비교한다.",
        why: "청구 경로의 집계와 SQL을 쓰지 않아야 비교가 뜻이 있다.",
        ref: "C-30",
      },
      {
        what: "실패한 호출도 받아서 기록하고 대사에 넣되 금액은 0으로 한다.",
        why: "버리면 보낸 양과 처리한 양이 맞지 않고, 실패가 얼마나 났는지 알 수 없다.",
        ref: "C-22",
      },
    ],
    steps: [
      { title: "보관 프로그램이 같은 큐를 따로 읽는다", detail: "이벤트를 고치지 않고 도착 날짜별 파일로 쌓는다. 파일을 다 쓴 뒤에 다음 위치를 옮긴다." },
      { title: "비교할 수 있는지 먼저 본다", detail: "워커와 보관소가 둘 다 큐의 끝까지 읽었을 때만 비교한다." },
      { title: "원본을 event_id로 한 번씩만 세어 더한다", detail: "앞선 날짜나 같은 날짜에 이미 있던 event_id는 재전송이므로 세지 않는다." },
      { title: "그 도착 날짜의 집계와 비교한다", detail: "다르면 어느 고객, 어느 모델에서 얼마나 다른지 남긴다." },
      { title: "마감 때는 금액도 비교한다", detail: "원본에서 다시 계산한 금액이 청구 경로의 금액과 같아야 마감된다." },
    ],
    verified: [
      "집계에 일부러 오차를 넣으면 대사가 어디가 다른지 찾아내고, 되돌리면 다시 맞는 것을 확인(ReconciliationTest). 첫 화면의 \"집계에 오차 넣기\"로도 볼 수 있다.",
      "대사가 맞지 않으면 마감이 거절되는 것을 확인(CloseAndCarryOverTest).",
    ],
    limits: [
      "대사는 그날의 event_id를 모두 메모리에 올린다. 하루 양이 크면 방식을 바꿔야 한다.",
      "보관 프로그램은 한 대로만 돈다.",
      "마감 뒤에 도착해 이월된 사용량은 금액 재계산 비교에 들어가지 않는다.",
      "보관소는 바꿔 끼울 수 있게 나눠 두었지만 지금 구현은 폴더 하나뿐이다.",
    ],
  },
  {
    slug: "close",
    title: "월 마감과 이월",
    stage: "월 마감과 이월, 청구서",
    lead: "마감한 달의 숫자와 청구서는 고치지 않는다. 늦게 온 사용량은 다음 열린 달로 넘긴다.",
    problem: [
      "청구서가 나간 뒤에 그 달의 숫자가 바뀌면 고객이 받은 청구서와 기록이 어긋난다.",
      "그렇다고 마감 뒤에 도착한 사용량을 버리면 쓴 만큼 청구하지 못한다.",
    ],
    decisions: [
      {
        what: "조건을 모두 통과했을 때만 달을 닫고 청구서를 만든다. 하나라도 걸리면 아무것도 바꾸지 않는다.",
        why: "확인되지 않은 숫자로 청구서를 내지 않는다.",
      },
      {
        what: "마감 뒤에 도착한 사용량은 그 달의 숫자를 건드리지 않고 다음 열린 달의 청구에 싣는다.",
        why: "마감한 달은 바뀌지 않으면서 사용량도 빠지지 않는다.",
        ref: "C-16",
      },
      {
        what: "단가는 요청 시각 기준, 청구할 달은 완료 시각 기준이다.",
        why: "고객은 요청한 순간의 가격을 보고 썼다. 처리 도중 단가가 올라도 더 받지 않는다.",
        ref: "C-26",
      },
      {
        what: "반올림은 끝까지 계산한 뒤 마지막에 한 번만 한다. 날짜 경계는 UTC다.",
        why: "줄마다 반올림하면 오차가 쌓인다. 고객이 어느 나라에 있든 한 기준으로 달이 바뀐다.",
        ref: "C-11, C-34",
      },
      {
        what: "실패한 호출은 청구하지 않는다.",
        why: "고객이 손해 보지 않는다는 원칙의 적용이다.",
        ref: "C-21",
      },
    ],
    steps: [
      { title: "마감을 요청한다", detail: "그 달의 행을 잠근다. 잠긴 동안 워커는 그 달의 사용량을 더하지 못한다." },
      { title: "조건을 본다", detail: "늦은 이벤트를 받는 유예 2시간이 지났는지, 워커와 보관소가 다 읽었는지, 단가를 찾지 못한 사용량이 없는지." },
      { title: "사용량을 대사한다", detail: "그 달이 시작된 뒤에 도착한 모든 날짜를 다시 비교한다." },
      { title: "금액을 다시 계산해 비교한다", detail: "원본과 단가표만으로 계산한 값과 청구 경로의 값." },
      { title: "닫고 청구서를 만든다", detail: "여기서부터 그 달의 집계와 청구서는 고치지 않는다." },
      { title: "그 뒤에 도착한 사용량", detail: "워커가 저장할 때 달의 상태를 읽어, 마감됐으면 청구할 달을 다음 열린 달로 적는다. 청구서에는 이월된 줄로 따로 보인다." },
    ],
    code: {
      caption: "워커가 청구할 달을 정할 때. 공유 잠금으로 읽어 마감과 엇갈리지 않게 한다",
      file: "server/.../worker/BatchWriter.java",
      text: `-- 쓴 달의 상태를 읽는다. 마감 트랜잭션은 이 잠금이 풀릴 때까지 기다린다.
SELECT status FROM billing_periods WHERE period_id = :id FOR SHARE

-- 마감됐으면 다음 열린 달을 찾는다.
SELECT period_id FROM billing_periods
 WHERE status = 'OPEN' AND period_id > :id
 ORDER BY period_id LIMIT 1
   FOR SHARE`,
    },
    verified: [
      "정답표의 1월 청구액은 22.087이고 마지막에 한 번 반올림해 22원이다(AnswerTableTest).",
      "1월을 마감한 뒤 1월에 쓴 사용량을 보내면 1월 청구서는 그대로이고 2월 청구서에 이월된 줄로 실리는 것을 확인(CloseAndCarryOverTest).",
    ],
    limits: [
      "마감은 요청을 받아서 한다. 정해진 시각에 스스로 마감하지는 않는다.",
      "이월된 사용량은 금액 재계산 비교에 들어가지 않는다.",
    ],
  },
  {
    slug: "reversal",
    title: "번복과 환불",
    stage: "청구서",
    lead: "잘못 청구된 호출은 기록을 고치지 않고 차감 기록을 더한다. 이미 받은 돈은 바로 돌려준다.",
    problem: [
      "같은 호출이 다른 event_id로 한 번 더 들어오면 중복 방지로는 거르지 못한다. 마감 뒤 검수에서야 드러난다.",
      "그때는 청구서가 이미 나갔고 돈도 받았을 수 있다.",
    ],
    decisions: [
      {
        what: "기존 숫자와 이미 나간 청구서는 고치지 않고 차감 기록을 새로 추가한다.",
        why: "마감한 달은 바뀌지 않는다는 원칙을 지킨다. 누가 언제 왜 되돌렸는지가 남는다.",
        ref: "C-14",
      },
      {
        what: "번복으로 생긴 초과분은 바로 환불한다.",
        why: "다음 달까지 고객의 돈을 쥐고 있으면 고객이 손해 보지 않는다는 원칙이 깨진다. 고객이 다음 달에 쓰지 않으면 돌려줄 길도 없다.",
        ref: "C-36",
      },
      {
        what: "환불할 금액은 차감한 뒤의 청구액 전체를 다시 한 번 반올림해 정한다.",
        why: "차감액을 따로 반올림하면 반올림을 두 번 하게 된다. 94.2에서 8.1을 빼면 86.1이고 86원이 맞는 청구액이라, 94원을 받았다면 8원을 돌려준다.",
        ref: "C-11",
      },
      {
        what: "환불 요청에는 멱등키를 붙이고, 사람이 다시 시도시킬 때는 결제 회사에 먼저 조회한다.",
        why: "응답만 잃은 환불을 한 번 더 보내면 두 번 환불된다.",
      },
    ],
    rejected: [
      { what: "DB의 숫자를 직접 고치기", why: "누가 언제 왜 고쳤는지 남지 않는다." },
      { what: "다음 달 청구에서 빼 주기", why: "그동안 고객의 돈을 쥐고 있게 된다." },
    ],
    steps: [
      { title: "event_id와 사유를 받는다", detail: "POST /v1/reversals. 마감되어 청구서에 실린 호출만 번복한다." },
      { title: "원본에서 그 이벤트를 찾아 금액을 다시 계산한다", detail: "원본 보관소의 이벤트와 요청 시각의 단가를 쓴다." },
      { title: "차감 기록과 환불할 것을 한 트랜잭션으로 적는다", detail: "고객 행을 잠근다. 같은 event_id는 한 번만 번복된다. 받은 돈이 맞는 청구액보다 많을 때만 환불을 적는다." },
      { title: "결제 회사에 환불을 요청한다", detail: "아직 받지 않은 청구서라면 환불 없이 받을 금액만 줄어든다." },
      { title: "실패하면 다시 시도한다", detail: "5초 간격으로 5번까지 같은 멱등키로 보낸다. 그래도 안 되면 사람이 보도록 남긴다." },
      { title: "사람이 다시 시도시킬 때", detail: "결제 회사의 취소 내역에서 이 환불의 참조 번호를 먼저 찾는다. 있으면 다시 보내지 않고 끝난 것으로 적는다. 없고 마지막 시도에서 2분이 지났으면 새 멱등키로 보낸다." },
    ],
    code: {
      caption: "차감 기록. 같은 event_id는 한 번만 들어간다",
      file: "server/.../payment/SettlementService.java",
      text: `INSERT INTO billing_adjustments (invoice_id, tenant_id, event_id, exact_amount, reason)
VALUES (:invoice, :tenant, :event, :amount, :reason)
ON CONFLICT (event_id) DO NOTHING`,
    },
    verified: [
      "번복, 환불할 돈이 없는 번복, 환불 실패 뒤 재시도와 사람 확인, 응답을 잃은 환불, 받기 전의 번복을 한 시험에서 확인(ReversalRefundTest). 청구서와 집계가 한 글자도 바뀌지 않는 것도 함께 본다.",
      "토스페이먼츠 테스트 모드에서 158원 결제 뒤 8원 부분 취소가 되는 것을 확인했고, 토스 쪽 조회 결과와 기록이 맞았다.",
      "토스는 같은 멱등키로 다시 보내면 처음의 실패 응답을 그대로 돌려준다는 것을 테스트 환경에서 확인했다.",
    ],
    limits: [
      "무엇이 두 번 청구됐는지 찾아 주지는 않는다. 번복할 event_id는 사람이 정한다.",
      "번복의 승인 절차는 아직 없다.",
      "토스가 오류를 돌려줄 때 재시도하고 사람 확인으로 넘어가는 흐름 전체는 가짜 결제와 흉내 낸 서버로만 시험했다.",
    ],
  },
  {
    slug: "toss",
    title: "토스 결제",
    stage: "청구서",
    lead: "결제창을 여는 걸음과 확정하는 걸음을 나누고, 결과를 모를 때는 다시 보내기 전에 조회한다.",
    problem: [
      "결제는 브라우저와 결제 회사를 거친다. 승인 응답을 잃으면 받았는지 못 받았는지 모르는 상태가 생긴다.",
      "금액이 브라우저를 거쳐 돌아오므로 그 값을 그대로 믿을 수 없다.",
      "카드 결제에는 최소 금액(100원)이 있다. 정답표의 청구서는 22원이다.",
    ],
    decisions: [
      {
        what: "결제와 환불은 토스페이먼츠 테스트 모드로 붙인다. 결제 회사는 인터페이스 뒤에 둔다.",
        why: "실제 돈은 움직이지 않는다. 시험에서는 가짜 구현으로 바꿔 끼운다.",
        ref: "C-37",
      },
      {
        what: "키는 환경 변수로만 받고 test_로 시작하는 키만 받는다. 키가 없거나 더미면 가짜 결제로 동작한다.",
        why: "실제 결제 키가 실수로 들어가도 쓰이지 않는다. 화면에는 어느 쪽으로 동작하는지 표시한다.",
      },
      {
        what: "받을 돈이 최소 결제 금액에 못 미치면 청구서는 그대로 두고 받지 않는다. 다음 달과 합친 금액이 넘으면 한 번에 받는다.",
        why: "청구서의 숫자는 건드리지 않는다. 결제 한 건이 청구서 여러 장을 받을 수 있게 한다.",
        ref: "C-38",
      },
      {
        what: "금액은 서버가 정하고, 확정할 때 돌아온 금액을 서버의 기록과 다시 맞춰 본다.",
        why: "브라우저를 거쳐 온 금액이 바뀌었으면 승인하지 않는다.",
      },
      {
        what: "승인 요청이 실패하거나 응답이 없으면 결제 회사에 조회해 실제 상태를 확인한다.",
        why: "응답만 잃었을 뿐 결제는 된 경우를 받지 못한 것으로 적으면 안 된다.",
      },
    ],
    steps: [
      { title: "결제를 시작한다", detail: "POST /v1/tenants/{고객}/checkout. 고객 행을 잠그고 받을 돈을 계산한다. 최소 금액에 못 미치면 거절한다." },
      { title: "주문을 적는다", detail: "상태 REQUESTED. 끝나지 않은 결제는 고객마다 하나만 있도록 DB가 막는다." },
      { title: "브라우저가 토스 결제창을 연다", detail: "카드 정보는 토스 창에만 들어간다. 이 서버는 보지 않는다." },
      { title: "결제창이 돌아온다", detail: "성공이면 결제 키, 주문 번호, 금액이 주소에 붙어 온다." },
      { title: "서버가 확정한다", detail: "POST /v1/payments/confirm. 금액을 대조하고 CONFIRMING으로 적은 뒤 토스에 승인을 요청한다." },
      { title: "결과를 적는다", detail: "성공이면 PAID. 결과를 모르면 조회로 확인하고 다시 시도한다. 끝내 알 수 없으면 사람이 보도록 남긴다." },
    ],
    code: {
      caption: "끝나지 않은 결제는 고객마다 하나. 같은 청구서를 두 결제가 동시에 받으려는 일을 DB가 막는다",
      file: "server/.../db/migration/V6__combined_payments.sql",
      text: `CREATE UNIQUE INDEX payments_one_open_per_tenant
    ON payments (tenant_id)
 WHERE status IN ('REQUESTED', 'CONFIRMING', 'NEEDS_ATTENTION');`,
    },
    verified: [
      "토스페이먼츠 테스트 모드에서 158원(1월 64원과 2월 94원) 카드 결제의 승인 확정을 확인했고, 토스 쪽 조회 결과와 기록이 맞았다.",
      "100원 미만 청구서가 다음 달과 합쳐져 받아지는 것을 확인(MinimumAmountCarryForwardTest).",
      "승인 응답을 잃었을 때 조회로 이어 가는 것은 흉내 낸 서버로 확인(TossPaymentGatewayTest).",
      "이미 받은 결제를 다시 승인하면 토스가 ALREADY_PROCESSED_PAYMENT로 답하는 것을 테스트 환경에서 확인했다.",
    ],
    limits: [
      "실패 경로는 실제 토스로 끝까지 돌려 보지 않았다.",
      "토스가 결과를 알려 주는 웹훅은 받지 않는다.",
      "카드 결제창만 붙였다.",
    ],
  },
];

export function findTopic(slug: string): Topic | undefined {
  return topics.find((t) => t.slug === slug);
}
