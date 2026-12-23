/**
 * "이게 최선일까?"에 대한 답. 구조도의 단계와 주제 페이지가 함께 쓴다.
 * 내용은 저장소의 문서(docs/)에 적힌 것만 옮겼다. 문서에 근거가 없는 칸은 비워 둔다.
 */
export interface Option {
  name: string;
  /** 얻는 것. 문서에 적힌 것이 없으면 비운다. */
  good?: string;
  /** 잃는 것 */
  lose?: string;
  chosen?: boolean;
}

export interface Source {
  /** 문서 이름. docs/ 아래 파일의 이름(확장자 없이) 또는 README */
  doc: string;
  /** 문서 안에서 찾아갈 제목의 일부 */
  at?: string;
  label: string;
}

export interface Best {
  id: string;
  /** 질문 */
  q: string;
  /** 한 줄 답 */
  a: string;
  options: Option[];
  /** 대신 감수한 것. 문서에 적힌 것이 없으면 비운다. */
  price?: string;
  /** 어떤 조건이면 다른 방법이 더 나은가 */
  switchWhen?: string;
  /** 처음 생각에서 바뀐 것 */
  changed?: { from: string; to: string };
  sources: Source[];
}

const list: Best[] = [
  {
    id: "queue-buffer",
    q: "왜 DB에 바로 쓰지 않고 큐를 두나?",
    a: "접수는 1초 안에 끝내야 하고 집계는 15분쯤 늦어도 되기 때문입니다.",
    options: [
      {
        name: "이벤트마다 DB에 바로 쓰기",
        lose: "초당 10만 번씩 DB를 갱신하게 된다. 피크만큼 처리 능력을 두면 평소에는 대부분 논다.",
      },
      {
        name: "처리가 끝난 뒤에만 답하기",
        lose: "보낸 쪽은 받았는지 사라졌는지 구분할 수 없고, 답이 올 때까지 원본을 들고 기다려야 한다.",
      },
      {
        name: "큐에 적재되면 접수 확인, 집계는 뒤에서",
        good: "몰린 만큼은 큐에 쌓였다가 뒤에 따라잡는다. 워커가 죽어도 큐에 원본이 남는다.",
        chosen: true,
      },
    ],
    price: "집계가 늦게 보입니다. 워커 처리량 60 MB/s는 피크 200 MB/s에 못 미치게 잡았습니다.",
    switchWhen:
      "사용량이 적고 피크도 DB가 버티면 큐 없이 DB에 바로 쓰는 쪽이 더 단순해서 낫습니다. 피크를 서비스가 버티지 못하게 되면 큐를 둡니다. 다만 평소 유입이 이미 처리량보다 많으면 큐만으로는 안 되고 워커나 저장 방식을 늘려야 합니다.",
    sources: [
      { doc: "Qurious_04", at: "Q27.", label: "큐는 언제 필요한가" },
      { doc: "Qurious_01", at: "Q4.", label: "접수 확인을 언제 돌려주나" },
      { doc: "Qurious_04", at: "Q6.", label: "접수 지연과 집계 지연" },
      { doc: "Qurious_04", at: "Q23.", label: "목표 수치" },
    ],
  },
  {
    id: "why-kafka",
    q: "큐 프로그램은 많은데 왜 Kafka인가?",
    a: "읽은 뒤에도 이벤트를 남겨 두어, 워커가 죽었다 살아났을 때 다시 읽을 수 있기 때문입니다.",
    options: [
      {
        name: "처리했다고 확인하면 지우는 큐",
        good: "단순하고 가볍다. 확인 전에 워커가 죽은 메시지는 다시 보내 준다.",
        lose: "이미 처리한 이벤트는 다시 읽을 수 없다. 책갈피부터 다시 읽기, 기억 되살리기, 원본 보관의 따로 읽기를 할 수 없다.",
      },
      {
        name: "읽어도 보관 기간 동안 남겨 두는 큐 (Kafka)",
        good: "워커는 DB의 책갈피부터 다시 읽고, 재시작하면 남은 이벤트로 기억을 되살린다. 원본 보관도 같은 이벤트를 따로 읽는다.",
        chosen: true,
      },
    ],
    price: "운영할 것이 더 많고 무겁습니다.",
    switchWhen: "다시 읽을 필요가 없고 양이 적으면 처리 후 지우는 단순한 큐가 낫습니다.",
    sources: [{ doc: "Qurious_04", at: "Q28.", label: "왜 Kafka인가" }],
  },
  {
    id: "partitions-workers",
    q: "왜 구역은 10개, 워커는 5대인가?",
    a: "한 구역은 워커 한 대만 읽으므로 구역 수가 워커 수의 상한이고, 10개는 워커를 10대까지 늘릴 여유입니다.",
    options: [
      {
        name: "급할 때 워커를 구역 수보다 많이 두기",
        lose: "구역 수를 넘는 워커는 맡을 구역이 없어 논다.",
      },
      {
        name: "구역 10개에 워커 5대로 시작",
        good: "밀리면 워커를 10대까지 늘릴 수 있다.",
        chosen: true,
      },
    ],
    price:
      "워커를 늘린 만큼 빨라지지는 않습니다. 개발 PC 측정에서 초당 1대 약 9,900건, 3대 약 17,900건, 5대 약 21,400건이었고 막는 곳은 CPU였습니다.",
    switchWhen:
      "밀림이 계속되면 먼저 워커를 10대까지 늘리고, 그 이상이면 구역 수를 늘립니다. 구역 수를 늘려도 중복은 DB의 event_id 기본 키에서 막힙니다.",
    sources: [
      { doc: "Qurious_04", at: "Q29.", label: "워커를 20대로 늘리면" },
      { doc: "README", at: "워커 수는", label: "측정값" },
    ],
  },
  {
    id: "partition-key",
    q: "왜 큐의 구역을 고객이 아니라 event_id로 나누나?",
    a: "대형 고객 한 곳이 몰려도 한 구역에 쌓이지 않게 하기 위해서입니다.",
    options: [
      {
        name: "고객 ID로 나누기",
        good: "한 고객을 워커 한 대가 맡아 잠금 경합이 없고 행도 늘지 않는다.",
        lose: "대형 고객의 트래픽이 한 구역, 한 워커에 몰린다. 같은 구역의 다른 고객까지 함께 밀린다.",
      },
      {
        name: "event_id로 나누기",
        good: "누가 몰려도 고르게 퍼진다. 같은 event_id의 재전송은 늘 같은 구역으로 간다.",
        chosen: true,
      },
    ],
    price: "한 고객의 이벤트를 여러 워커가 다룹니다. 그래서 합계 행을 구역별로 나눠 더하고 읽을 때 합칩니다.",
    switchWhen: "지연이 15분을 자주 넘으면 대형 고객에게 전용 자원을 따로 떼어 주는 안을 검토 중입니다.",
    sources: [
      { doc: "Qurious_04", at: "Q20.", label: "큐 구역은 무엇으로 나눌까" },
      { doc: "Qurious_01", at: "Q3.", label: "대형 고객이 문제가 되는 이유" },
      { doc: "04-decisions", at: "3.2", label: "검토 중: 대형 고객" },
    ],
  },
  {
    id: "no-redis",
    q: "왜 Redis 같은 메모리 서버가 없나?",
    a: "덧셈은 나눠 더해도 결과가 같아서, 워커 메모리와 DB만으로 충분하기 때문입니다.",
    options: [
      {
        name: "이벤트마다 DB의 합계를 갱신",
        lose: "DB 쓰기 횟수가 유입량을 그대로 따라간다.",
      },
      {
        name: "Redis에 먼저 더하고 DB로 옮기기",
        good: "DB 쓰기가 줄어든다.",
        lose: "Redis에는 반영됐는데 DB에는 안 된 상태를 걱정할 단계가 하나 더 생긴다. 메모리 서버가 죽으면 그 안의 값은 사라진다.",
      },
      {
        name: "고객마다 전담 워커 한 대",
        good: "잠금도 없고 행도 늘지 않는다.",
        lose: "워커 한 대의 한계를 넘으면 큐가 끝없이 쌓인다. 몰릴 때만 전환하는 로직은 복잡하다.",
      },
      {
        name: "워커 메모리에서 합쳐 구역별 행에 더하기",
        good: "묶음 하나가 몇 행의 더하기로 줄고, 워커끼리 같은 행을 두고 기다리지 않는다.",
        chosen: true,
      },
    ],
    price: "합계 행이 구역 수만큼 늘어나고, 읽을 때 합쳐야 합니다.",
    switchWhen: "실시간으로 한도를 넘는 호출을 막는 기능이 범위에 들어오면 Redis를 다시 검토합니다.",
    changed: { from: "워커 앞에 임시 메모리 서버(Redis)를 둔다", to: "두지 않는다 (C-05)" },
    sources: [
      { doc: "Qurious_04", at: "Q1.", label: "Redis를 두어야 할까" },
      { doc: "Qurious_02", at: "Q2.", label: "대형 고객과 잠금" },
      { doc: "Qurious_01", at: "Q6.", label: "메모리 서버는 휘발된다" },
    ],
  },
  {
    id: "bookmark-in-db",
    q: "왜 어디까지 읽었는지를 큐가 아니라 DB에 적나?",
    a: "합계와 책갈피가 함께 반영되거나 함께 취소되어야 두 번 더해지지 않기 때문입니다.",
    options: [
      {
        name: "합계는 DB에, 책갈피는 큐에 따로",
        lose: "그 사이에 워커가 죽으면 합계는 저장됐는데 책갈피는 그대로다. 다시 읽으면 같은 구간이 두 번 더해진다.",
      },
      {
        name: "묶음 안에도 책갈피 두기",
        lose: "묶음 안에는 순서가 없다. 전부 반영되거나 전혀 안 되면 중간 위치를 기억할 필요가 없다.",
      },
      {
        name: "합계와 책갈피를 한 트랜잭션으로, 내가 알던 위치일 때만",
        good: "큐를 다시 읽어 생기는 중복이 원천적으로 없다. 늦게 깨어난 워커의 저장은 거절된다.",
        chosen: true,
      },
    ],
    price: "죽은 워커가 읽던 묶음은 다음 워커가 다시 읽습니다. 서버가 같은 일을 두 번 하는 비용은 감수합니다.",
    changed: { from: "책갈피는 큐나 DB 어느 쪽에 두어도 된다", to: "합계와 같은 DB에 둔다 (C-27)" },
    sources: [
      { doc: "Qurious_04", at: "Q19.", label: "합계와 책갈피를 따로 저장하면" },
      { doc: "Qurious_04", at: "Q11.", label: "늦게 깨어난 워커" },
      { doc: "Qurious_04", at: "Q2.", label: "묶음 안의 책갈피" },
    ],
  },
  {
    id: "dedupe-where",
    q: "왜 중복을 워커끼리 맞추지 않고 DB에서 막나?",
    a: "최악의 사고는 이중 청구이고, 그것을 확실히 막는 곳은 사라지지 않는 저장소뿐이기 때문입니다.",
    options: [
      {
        name: "워커끼리 처리 중인 것을 실시간으로 맞추기",
        lose: "처리량을 크게 깎는다.",
      },
      {
        name: "공용 캐시에 처리 중 표시만 두기",
        good: "불필요한 중복 연산이 줄어든다.",
        lose: "캐시는 사라질 수 있어 최종 방어선이 될 수 없다.",
      },
      {
        name: "도착 시각이나 날짜로 같은 것인지 판단",
        lose: "다시 보낼 때마다 달라지는 값이라 기준이 될 수 없다.",
      },
      {
        name: "event_id를 DB에 한 번만 들어가게, 워커는 1분만 기억",
        good: "워커의 기억이 비었든 틀렸든 같은 event_id는 한 번만 더해진다.",
        chosen: true,
      },
    ],
    price: "드물게 서버가 같은 이벤트를 두 번 계산합니다. 고객이 아니라 우리 쪽의 작은 손해입니다.",
    sources: [
      { doc: "Qurious_01", at: "Q5.", label: "워커끼리 통신해야 할까" },
      { doc: "Qurious_04", at: "Q9.", label: "무엇으로 중복을 알아볼까" },
      { doc: "Qurious_04", at: "Q21.", label: "기억은 얼마나 오래" },
    ],
  },
  {
    id: "rdb",
    q: "왜 관계형 DB인가?",
    a: "여러 변경을 한 번에 성공시키거나 취소하는 일과, 같은 것이 두 번 들어가지 않게 하는 일을 DB가 보장해야 하기 때문입니다.",
    options: [
      {
        name: "비관계형 저장소와 앞단의 형식 검사",
        good: "필수 필드 검사는 이것으로도 된다.",
        lose: "여러 테이블을 묶는 트랜잭션, 엔진이 지키는 고유 제약, 정확한 소수 계산이 빠진다.",
      },
      {
        name: "전부 관계형 DB에 쌓기",
        lose: "한 달 260억 건의 원본까지 받게 된다.",
      },
      {
        name: "원본은 큐와 파일 보관소에, 정산 원장만 관계형 DB에",
        good: "DB가 가장 잘하는 일에만 DB를 쓴다.",
        chosen: true,
      },
    ],
    sources: [{ doc: "Qurious_03", at: "Q4.", label: "왜 관계형 DB를 써야 할까" }],
  },
  {
    id: "raw-archive",
    q: "왜 원본을 따로 보관하고 다시 더해 보나?",
    a: "같은 코드로 만든 두 값은 같은 곳에서 같이 틀리므로, 정답지는 다른 길로 만들어야 하기 때문입니다.",
    options: [
      {
        name: "워커 메모리의 값과 견주기",
        lose: "토큰 수만 있고 금액이 없다. 장애가 나면 사라지는 값이라 정답지가 될 수 없다.",
      },
      {
        name: "같은 경로에서 나온 값끼리 견주기",
        lose: "같이 틀리므로 차이가 나지 않는다.",
      },
      {
        name: "매일 정해진 시각에 접수를 멈추고 점검",
        lose: "하루 종일 받는 서비스를 그때마다 끊을 수 없다.",
      },
      {
        name: "고치지 않은 원본을 따로 쌓고, 단순한 별도 코드로 다시 더해 견주기",
        good: "집계 코드가 아무리 복잡해져도 결과가 맞는지를 확인할 수 있다. 틀리면 청구서가 나가기 전에 멈춘다.",
        chosen: true,
      },
    ],
    price: "원본을 한 벌 더 보관합니다. 맞지 않으면 그 달은 마감되지 않습니다.",
    sources: [
      { doc: "Qurious_02", at: "Q5.", label: "1원도 안 틀렸다는 것을 어떻게 확인하나" },
      { doc: "Qurious_04", at: "Q22.", label: "금액은 무엇과 비교하나" },
      { doc: "Qurious_04", at: "Q3.", label: "메모리 값과 교차검증" },
    ],
  },
  {
    id: "closed-immutable",
    q: "왜 마감한 달에 늦게 온 사용량을 그 달에 넣지 않나?",
    a: "이미 나간 청구서와 기록이 어긋나면 안 되기 때문입니다. 다음 달 청구서에 따로 싣습니다.",
    options: [
      {
        name: "마감한 달을 고쳐 청구서를 다시 내기",
        lose: "고객이 받은 청구서와 기록이 달라진다.",
      },
      {
        name: "늦은 사용량은 버리기",
        lose: "쓴 만큼 청구하지 못하고, 보낸 양과 처리한 양이 맞지 않게 된다.",
      },
      {
        name: "마감한 달은 그대로 두고 다음 열린 달로 넘기기",
        good: "마감한 숫자는 바뀌지 않는다. 언제 쓴 것인지와 어느 달에 청구되는지를 따로 적어 설명할 수 있다.",
        chosen: true,
      },
    ],
    price: "고객은 1월에 쓴 것을 2월 청구서에서 보게 됩니다.",
    sources: [
      { doc: "Qurious_02", at: "Q4.", label: "마감 뒤에 도착한 사용량" },
      { doc: "04-decisions", at: "3.6", label: "검토 중: 마감 조건" },
    ],
  },
  {
    id: "price-time",
    q: "왜 단가를 완료한 시각이 아니라 요청한 시각으로 고르나?",
    a: "고객은 요청한 순간의 가격을 보고 썼기 때문입니다.",
    options: [
      {
        name: "큐에 들어온 순번으로 단가 경계를 긋기",
        lose: "예전 가격일 때 쓴 요청이 늦게 도착하면 새 가격으로 잘못 청구된다.",
      },
      {
        name: "완료한 시각의 단가",
        lose: "처리하는 사이에 단가가 오르면 고객이 동의하지 않은 가격을 내게 된다.",
      },
      {
        name: "요청한 시각의 단가, 청구할 달은 완료한 시각으로",
        good: "단가가 바뀌어도 표에 행만 추가하면 된다.",
        chosen: true,
      },
    ],
    price: "시각의 축이 셋(요청, 완료, 도착)이 되고, 집계에 요청한 시각의 구간을 남겨 두어야 합니다.",
    changed: { from: "완료한 시각의 단가를 적용한다", to: "요청한 시각의 단가를 적용한다 (C-26)" },
    sources: [
      { doc: "Qurious_04", at: "Q18.", label: "어느 단가를 적용할까" },
      { doc: "Qurious_03", at: "Q2.", label: "큐 순번으로 경계를 그으면" },
    ],
  },
  {
    id: "reversal-how",
    q: "왜 틀린 청구를 DB에서 바로 고치지 않나?",
    a: "누가 언제 왜 고쳤는지가 남아야 하고, 마감한 달은 바뀌지 않아야 하기 때문입니다.",
    options: [
      {
        name: "DB의 숫자를 직접 고치기",
        lose: "고친 흔적이 남지 않고, 마감한 달은 고치지 않는다는 원칙이 깨진다.",
      },
      {
        name: "기존 숫자는 두고 차감 기록을 더하기",
        good: "번복한다는 결과는 같고, 무엇이 왜 바뀌었는지가 남는다.",
        chosen: true,
      },
    ],
    price: "번복해도 반올림 때문에 환불이 0원일 수 있습니다. 번복의 승인 절차는 아직 없습니다.",
    changed: { from: "DB를 직접 고쳐서라도 번복한다", to: "차감 기록을 추가한다 (C-14)" },
    sources: [
      { doc: "Qurious_04", at: "Q14.", label: "어떻게 되돌릴까" },
      { doc: "04-decisions", at: "3.7", label: "검토 중: 금액" },
    ],
  },
  {
    id: "refund-when",
    q: "왜 다음 달에 빼 주지 않고 바로 환불하나?",
    a: "그때까지 고객의 돈을 쥐고 있게 되고, 다음 달에 쓰지 않으면 돌려줄 길도 없기 때문입니다.",
    options: [
      {
        name: "다음 달 청구에서 빼 주기",
        lose: "고객이 손해 보지 않는다는 원칙이 깨진다.",
      },
      {
        name: "반올림한 금액끼리 빼서 환불액 구하기",
        lose: "1원씩 어긋난다.",
      },
      {
        name: "바로 환불, 환불액은 번복분을 빼고 다시 한 번만 반올림",
        good: "더 받은 만큼만 정확히 돌려준다.",
        chosen: true,
      },
    ],
    price: "환불은 바깥 시스템을 부르는 일이라 DB 트랜잭션에 묶을 수 없습니다. 먼저 적고, 부르고, 결과를 적으며, 다시 불러도 한 번만 환불되게 고정된 키를 보냅니다.",
    sources: [
      { doc: "Qurious_04", at: "Q25.", label: "더 받은 돈은 언제 돌려줄까" },
      { doc: "04-decisions", at: "3.7", label: "검토 중: 금액" },
    ],
  },
  {
    id: "min-amount",
    q: "왜 최소 결제 금액에 못 미치는 청구서를 올려 받지 않나?",
    a: "계산한 대로 청구한다는 것을 지키기 위해서입니다. 청구서는 그대로 두고 받는 시점만 미룹니다.",
    options: [
      {
        name: "청구서의 금액을 최소 금액으로 올리기",
        lose: "계산한 대로 청구한다는 것이 깨진다.",
      },
      {
        name: "청구서는 그대로, 다음 달과 합쳐 최소 금액을 넘으면 한 번에 받기",
        good: "청구서의 숫자는 바뀌지 않는다.",
        chosen: true,
      },
    ],
    price: "결제 한 건이 청구서 여러 장을 받게 되어, 청구서마다 얼마를 받았는지 따로 적어야 합니다.",
    sources: [{ doc: "Qurious_04", at: "Q26.", label: "최소 금액에 못 미치는 청구서" }],
  },
];

const byId = new Map(list.map((b) => [b.id, b]));
const pick = (ids: string[]): Best[] => ids.map((id) => byId.get(id)!);

/** 구조도의 단계별 질문 */
export const bestByStage: Record<string, Best[]> = {
  intake: pick(["queue-buffer"]),
  queue: pick(["why-kafka", "partition-key"]),
  worker: pick(["partitions-workers", "no-redis", "bookmark-in-db"]),
  db: pick(["dedupe-where", "rdb"]),
  archive: pick(["raw-archive"]),
  recon: pick(["raw-archive"]),
  close: pick(["closed-immutable"]),
  invoice: pick(["price-time", "reversal-how"]),
  pay: pick(["refund-when", "min-amount"]),
};

/** 주제 페이지별 질문 */
export const bestByTopic: Record<string, Best[]> = {
  intake: pick(["queue-buffer", "why-kafka", "partition-key"]),
  dedupe: pick(["dedupe-where"]),
  failover: pick(["bookmark-in-db"]),
  aggregation: pick(["no-redis", "partitions-workers", "rdb"]),
  reconcile: pick(["raw-archive"]),
  close: pick(["closed-immutable", "price-time"]),
  reversal: pick(["reversal-how", "refund-when"]),
  toss: pick(["min-amount"]),
};

/** 첫 페이지에 내놓는, 전체 구조에 대한 질문 */
export const bestForOverview: Best[] = pick([
  "queue-buffer",
  "why-kafka",
  "partition-key",
  "partitions-workers",
  "no-redis",
  "bookmark-in-db",
  "dedupe-where",
  "raw-archive",
  "rdb",
  "closed-immutable",
  "refund-when",
]);
