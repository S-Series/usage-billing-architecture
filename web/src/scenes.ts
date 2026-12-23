import type { Frame, Scene, Token } from "./Motion";

/**
 * 주제별 움직이는 도식의 장면. 순서는 server/의 실제 처리 순서를 따른다.
 * 숫자는 설명을 위한 작은 예시다. 정답표와 시연 고객의 값(22원, 94원, 158원 등)은 실제 값이다.
 */
const t = (id: string, label: string, at: string, slot: number, tone?: Token["tone"]): Token => ({
  id,
  label,
  at,
  slot,
  tone,
});

/** 같은 상자에 차례로 놓는다. */
const row = (ids: string[], at: string, tone?: Token["tone"], from = 0): Token[] =>
  ids.map((id, i) => t(id, /^\d+[a-z]$/.test(id) ? id.slice(0, -1) : id, at, from + i, tone));

// ---------------------------------------------------------------- 워커 장애와 인계
const failoverFrames: Frame[] = [
  {
    title: "큐에 여섯 건이 있다",
    text: "구역 하나에 이벤트 0번부터 5번까지 들어와 있습니다. 워커 1이 이 구역을 맡았고, DB의 책갈피는 0입니다.",
    nodes: {
      queue: { state: "0 ~ 5", lines: ["읽어 가도 지우지 않는다"] },
      w1: { state: "구역 담당", lines: ["묶음: 없음"] },
      w2: { state: "대기", tone: "dim", lines: [] },
      db: { state: "정상", lines: ["책갈피 = 0", "합계 = 0건"] },
    },
    tokens: row(["0", "1", "2", "3", "4", "5"], "queue"),
  },
  {
    title: "워커 1이 0, 1, 2를 읽어 묶음을 만든다",
    text: "읽기 시작한 위치 0을 함께 기억합니다. 아직 DB에는 아무것도 쓰지 않았습니다.",
    nodes: { w1: { lines: ["묶음: 0, 1, 2", "읽기 시작한 위치 = 0"] } },
    tokens: [...row(["0", "1", "2"], "w1"), ...row(["3", "4", "5"], "queue", undefined, 3)],
  },
  {
    title: "책갈피와 합계를 한 트랜잭션으로 저장한다",
    text: "책갈피가 0일 때만 3으로 옮기고, event_id를 기록하고, 합계를 더합니다. 셋이 함께 반영됩니다.",
    why: "합계는 저장됐는데 책갈피는 안 옮겨진 상태가 없어야 다시 읽어도 두 번 더해지지 않습니다. 그래서 책갈피를 큐가 아니라 합계와 같은 DB에 둡니다.",
    nodes: { w1: { lines: ["묶음: 없음"] }, db: { state: "커밋", tone: "accent", lines: ["책갈피 = 3", "합계 = 3건"] } },
    tokens: [...row(["0", "1", "2"], "db"), ...row(["3", "4", "5"], "queue", undefined, 3)],
  },
  {
    title: "워커 1이 3, 4, 5를 읽는다",
    text: "다음 묶음입니다. 읽기 시작한 위치는 3입니다.",
    nodes: { w1: { lines: ["묶음: 3, 4, 5", "읽기 시작한 위치 = 3"] }, db: { state: "정상", tone: "ok" } },
    tokens: [...row(["0", "1", "2"], "db"), ...row(["3", "4", "5"], "w1")],
  },
  {
    title: "저장 직전에 워커 1이 죽는다",
    text: "메모리에 있던 묶음 3, 4, 5는 사라졌습니다. DB의 책갈피는 여전히 3이고 합계도 3건입니다.",
    why: "묶음이 사라져도 책갈피가 함께 옮겨지지 않았으므로 잃은 것이 없습니다. 큐는 이벤트를 지우지 않고 갖고 있습니다.",
    nodes: { w1: { state: "죽음", tone: "dead", lines: ["묶음이 사라졌다"] } },
    tokens: [...row(["0", "1", "2"], "db"), ...row(["3", "4", "5"], "w1", "lost")],
  },
  {
    title: "큐가 구역을 워커 2에게 넘긴다",
    text: "응답이 10초 동안 끊기면 넘어갑니다. 워커 2는 DB의 책갈피 3을 읽고, 책갈피 앞의 최근 이벤트 0, 1, 2는 event_id만 다시 읽어 기억합니다.",
    nodes: {
      w2: { state: "구역 담당", tone: "ok", lines: ["책갈피 3부터 읽는다", "기억: 0, 1, 2"] },
      queue: { lines: ["3, 4, 5가 그대로 남아 있다"] },
    },
    tokens: [...row(["0", "1", "2"], "db"), ...row(["3b", "4b", "5b"], "queue", undefined, 3)],
  },
  {
    title: "워커 2가 3, 4, 5를 다시 읽는다",
    text: "저장되지 않았던 구간이 그대로 다시 읽힙니다. 이미 저장된 0, 1, 2는 다시 읽지 않습니다.",
    nodes: { w2: { lines: ["묶음: 3, 4, 5", "읽기 시작한 위치 = 3"] } },
    tokens: [...row(["0", "1", "2"], "db"), ...row(["3b", "4b", "5b"], "w2")],
  },
  {
    title: "워커 2가 저장한다",
    text: "책갈피가 3에서 6으로 옮겨지고 합계는 6건이 됩니다. 빠진 것도, 두 번 더해진 것도 없습니다.",
    nodes: { w2: { lines: ["묶음: 없음"] }, db: { state: "커밋", tone: "accent", lines: ["책갈피 = 6", "합계 = 6건"] } },
    tokens: [...row(["0", "1", "2"], "db"), ...row(["3b", "4b", "5b"], "db", undefined, 3)],
  },
  {
    title: "워커 1이 죽은 것이 아니라 멈춰 있었다면",
    text: "늦게 돌아온 워커 1이 들고 있던 3, 4, 5를 저장하려 합니다. 자기가 아는 책갈피는 3인데 DB는 6입니다. 한 행도 바뀌지 않고 묶음 전체가 취소됩니다.",
    why: "저장은 책갈피가 내가 읽기 시작한 위치와 같을 때만 됩니다. 이 조건이 없으면 3, 4, 5가 두 번 더해집니다.",
    nodes: {
      w1: { state: "늦게 돌아옴", tone: "warn", lines: ["묶음: 3, 4, 5", "읽기 시작한 위치 = 3"] },
      db: { state: "거절", tone: "warn", lines: ["책갈피 = 6 (3이 아님)", "합계 = 6건"] },
    },
    tokens: [
      ...row(["0", "1", "2"], "db"),
      ...row(["3b", "4b", "5b"], "db", undefined, 3),
      ...row(["3c", "4c", "5c"], "w1", "dup"),
    ],
  },
  {
    title: "워커 1은 DB의 위치를 따른다",
    text: "들고 있던 묶음을 버리고 DB의 책갈피로 옮깁니다. 합계는 6건 그대로입니다.",
    nodes: {
      w1: { state: "대기", tone: "dim", lines: ["묶음을 버렸다"] },
      db: { state: "정상", tone: "ok", lines: ["책갈피 = 6", "합계 = 6건"] },
    },
    tokens: [...row(["0", "1", "2"], "db"), ...row(["3b", "4b", "5b"], "db", undefined, 3)],
  },
];

const failover: Scene = {
  height: 420,
  nodes: [
    { id: "queue", title: "큐 · 구역 3", x: 210, y: 10, w: 300 },
    { id: "w1", title: "워커 1", x: 60, y: 160, w: 280 },
    { id: "w2", title: "워커 2", x: 380, y: 160, w: 280 },
    { id: "db", title: "PostgreSQL · 한 트랜잭션", x: 210, y: 310, w: 300 },
  ],
  edges: [
    ["queue", "w1"],
    ["queue", "w2"],
    ["w1", "db"],
    ["w2", "db"],
  ],
  frames: failoverFrames,
};

// ---------------------------------------------------------------- 접수와 큐
const intake: Scene = {
  height: 560,
  nodes: [
    { id: "gw", title: "게이트웨이", x: 210, y: 10, w: 300 },
    { id: "ingest", title: "수집 서버", x: 210, y: 150, w: 300 },
    { id: "p0", title: "큐 · 구역 0", x: 30, y: 300, w: 200 },
    { id: "p1", title: "큐 · 구역 1", x: 260, y: 300, w: 200 },
    { id: "p2", title: "큐 · 구역 2", x: 490, y: 300, w: 200 },
    { id: "worker", title: "워커", x: 210, y: 450, w: 300 },
  ],
  edges: [
    ["gw", "ingest"],
    ["ingest", "p0"],
    ["ingest", "p1"],
    ["ingest", "p2"],
    ["p0", "worker"],
    ["p1", "worker"],
    ["p2", "worker"],
  ],
  frames: [
    {
      title: "게이트웨이가 이벤트를 보낸다",
      text: "LLM 호출 한 건이 이벤트 한 건입니다. A, B, C 세 건이 옵니다.",
      nodes: {
        gw: { lines: ["POST /v1/events"] },
        ingest: { state: "대기", lines: [] },
        worker: { state: "뒤에서 처리", tone: "dim", lines: [] },
      },
      tokens: row(["A", "B", "C"], "gw"),
    },
    {
      title: "수집 서버가 도착 시각을 붙인다",
      text: "이벤트에 ingested_at을 서버의 시계로 적습니다.",
      why: "과금 기준 값을 보내는 쪽이 정하면 시계 오차나 조작이 그대로 청구에 들어갑니다. 이 시각의 날짜가 나중에 대사를 자르는 기준이 됩니다.",
      nodes: { ingest: { state: "접수 중", lines: ["ingested_at = 서버 시각"] } },
      tokens: row(["A", "B", "C"], "ingest"),
    },
    {
      title: "event_id로 구역을 고른다",
      text: "큐에 넣을 때 키가 event_id입니다. 이벤트가 구역에 고르게 퍼집니다.",
      nodes: { ingest: { lines: ["큐의 확인을 기다린다"] } },
      tokens: [t("A", "A", "p0", 0), t("B", "B", "p2", 0), t("C", "C", "p1", 0)],
    },
    {
      title: "큐가 받았다고 확인하면 202로 답한다",
      text: "접수는 여기까지입니다. 집계는 워커가 뒤에서 하고, 게이트웨이는 그것을 기다리지 않습니다.",
      why: "접수 확인은 피크에도 1초 안에 돌려줘야 하지만 집계는 15분쯤 늦어도 됩니다. 몰린 만큼은 큐에 쌓였다가 뒤에 따라잡습니다.",
      nodes: { ingest: { state: "202 접수됨", tone: "accent", lines: ["큐가 받았다고 확인했다"] } },
      tokens: [t("A", "A", "p0", 0), t("B", "B", "p2", 0), t("C", "C", "p1", 0)],
    },
    {
      title: "같은 이벤트가 다시 온다",
      text: "A가 같은 event_id로 한 번 더 옵니다. 같은 구역 0으로 갑니다.",
      why: "같은 event_id는 늘 같은 구역으로 가므로, 그 구역을 맡은 워커 한 대의 기억만으로 곧바로 온 재전송을 걸러낼 수 있습니다.",
      nodes: { ingest: { state: "접수 중", tone: "ok", lines: ["키 = event_id"] } },
      tokens: [t("A", "A", "p0", 0), t("B", "B", "p2", 0), t("C", "C", "p1", 0), t("A2", "A", "p0", 1, "dup")],
    },
    {
      title: "큐가 1초 안에 확인하지 못하면",
      text: "D는 접수되지 않았다고 답합니다(503). 받았다고 답하지 않았으므로 보낸 쪽이 같은 event_id로 다시 보내야 합니다.",
      why: "확인 전에 받았다고 답하면, 큐에 들어가지 못한 이벤트를 보낸 쪽은 받은 줄 알고 다시 보내지 않습니다. 게이트웨이가 다시 보내는 부분은 아직 만들지 않았습니다.",
      nodes: { ingest: { state: "503 접수 안 됨", tone: "warn", lines: ["큐의 확인이 오지 않았다"] } },
      tokens: [
        t("A", "A", "p0", 0),
        t("B", "B", "p2", 0),
        t("C", "C", "p1", 0),
        t("A2", "A", "p0", 1, "dup"),
        t("D", "D", "ingest", 0, "lost"),
      ],
    },
    {
      title: "워커가 뒤에서 읽어 간다",
      text: "큐에 쌓인 이벤트를 워커가 묶음으로 읽습니다. 재전송된 A가 한 번만 더해지는 과정은 중복 방지에서 이어집니다.",
      nodes: { ingest: { state: "대기", tone: "ok", lines: [] }, worker: { state: "처리 중", tone: "ok" } },
      tokens: [t("A", "A", "worker", 0), t("B", "B", "worker", 2), t("C", "C", "worker", 1), t("A2", "A", "worker", 3, "dup")],
    },
  ],
};

// ---------------------------------------------------------------- 중복 방지
const dedupe: Scene = {
  height: 560,
  nodes: [
    { id: "queue", title: "큐 · 구역 3", x: 210, y: 10, w: 300 },
    { id: "worker", title: "워커", x: 210, y: 150, w: 300 },
    { id: "pe", title: "DB · processed_events", x: 210, y: 300, w: 300 },
    { id: "usage", title: "DB · 합계", x: 210, y: 450, w: 300 },
  ],
  edges: [
    ["queue", "worker"],
    ["worker", "pe"],
    ["pe", "usage"],
  ],
  frames: [
    {
      title: "큐에 A, B, 그리고 A의 재전송이 있다",
      text: "A는 접수 확인을 못 받은 쪽이 한 번 더 보낸 것입니다. event_id가 같습니다.",
      nodes: {
        worker: { lines: ["기억: 없음"] },
        pe: { lines: ["event_id: 없음"] },
        usage: { lines: ["합계 = 0건"] },
      },
      tokens: [t("A", "A", "queue", 0), t("B", "B", "queue", 1), t("A2", "A", "queue", 2, "dup")],
    },
    {
      title: "워커가 묶음으로 읽는다",
      text: "같은 묶음 안에 이미 A가 있으므로 두 번째 A는 여기서 버립니다.",
      nodes: { worker: { lines: ["묶음: A, B", "같은 묶음의 A는 버린다"] } },
      tokens: [t("A", "A", "worker", 0), t("B", "B", "worker", 1), t("A2", "A", "worker", 2, "lost")],
    },
    {
      title: "event_id를 DB에 넣어 본다",
      text: "INSERT ... ON CONFLICT DO NOTHING RETURNING. 새로 들어간 event_id만 돌아옵니다. A와 B가 돌아왔습니다.",
      why: "마지막 판정은 DB가 합니다. event_id 기록과 더하기를 같은 트랜잭션에 넣어, 기록만 남고 더하기가 빠지는 일이 없게 합니다.",
      nodes: { pe: { state: "새로 2건", tone: "accent", lines: ["event_id: A, B"] } },
      tokens: [t("A", "A", "pe", 0), t("B", "B", "pe", 1)],
    },
    {
      title: "돌아온 이벤트만 더한다",
      text: "합계가 2건이 됩니다. 워커는 저장이 끝난 A와 B를 1분 동안 기억합니다.",
      nodes: {
        worker: { lines: ["기억: A, B (1분)"] },
        pe: { state: "정상", tone: "ok" },
        usage: { state: "커밋", tone: "accent", lines: ["합계 = 2건"] },
      },
      tokens: [t("A", "A", "usage", 0), t("B", "B", "usage", 1)],
    },
    {
      title: "곧바로 B가 다시 온다",
      text: "워커의 기억에 B가 있습니다. DB에 가지 않고 버립니다.",
      why: "재전송은 대부분 곧바로 옵니다. DB까지 가기 전에 걸러 쓰기를 줄입니다. 기억은 사라져도 되는 값이라 틀려도 결과는 같습니다.",
      nodes: { worker: { state: "기억에서 거름", tone: "warn" }, usage: { state: "정상", tone: "ok" } },
      tokens: [t("A", "A", "usage", 0), t("B", "B", "usage", 1), t("B2", "B", "worker", 0, "dup")],
    },
    {
      title: "한참 뒤에 A가 또 온다",
      text: "1분이 지나 워커의 기억에는 없습니다. 묶음에 담겨 DB까지 갑니다.",
      nodes: { worker: { state: "정상", tone: "ok", lines: ["기억: 없음 (1분 지남)", "묶음: A"] } },
      tokens: [t("A", "A", "usage", 0), t("B", "B", "usage", 1), t("A3", "A", "worker", 0, "dup")],
    },
    {
      title: "DB가 막는다",
      text: "A는 이미 있어서 들어가지 않고, 돌아오지도 않습니다. 더하지 않습니다. 합계는 2건 그대로이고 중복 1건으로만 셉니다.",
      why: "워커의 기억이 비어 있든 틀렸든, 같은 event_id는 DB의 기본 키에서 한 번만 통과합니다. 이것이 최종 방어선입니다.",
      nodes: {
        worker: { lines: ["묶음: 없음"] },
        pe: { state: "이미 있음", tone: "warn", lines: ["event_id: A, B", "A는 들어가지 않는다"] },
        usage: { lines: ["합계 = 2건 (그대로)"] },
      },
      tokens: [t("A", "A", "usage", 0), t("B", "B", "usage", 1), t("A3", "A", "pe", 3, "lost")],
    },
  ],
};

// ---------------------------------------------------------------- 집계와 병목
const aggregation: Scene = {
  height: 560,
  nodes: [
    { id: "p0", title: "큐 · 구역 0", x: 60, y: 10, w: 280 },
    { id: "p1", title: "큐 · 구역 1", x: 380, y: 10, w: 280 },
    { id: "w1", title: "워커 1", x: 60, y: 150, w: 280 },
    { id: "w2", title: "워커 2", x: 380, y: 150, w: 280 },
    { id: "r0", title: "합계 행 · 구역 0", x: 60, y: 300, w: 280 },
    { id: "r1", title: "합계 행 · 구역 1", x: 380, y: 300, w: 280 },
    { id: "sum", title: "읽을 때 합친다", x: 210, y: 450, w: 300 },
  ],
  edges: [
    ["p0", "w1"],
    ["p1", "w2"],
    ["w1", "r0"],
    ["w2", "r1"],
    ["r0", "sum"],
    ["r1", "sum"],
  ],
  frames: [
    {
      title: "대형 고객 한 곳의 이벤트가 두 구역에 퍼져 있다",
      text: "구역을 event_id로 나누기 때문에 한 고객의 이벤트가 여러 구역으로 갑니다. 한 건이 입력 토큰 100개라고 합시다.",
      nodes: {
        r0: { lines: ["고객 X · 0"] },
        r1: { lines: ["고객 X · 0"] },
        sum: { lines: ["SUM = 0"] },
      },
      tokens: [...row(["a", "b", "c"], "p0"), ...row(["d", "e", "f"], "p1")],
    },
    {
      title: "워커가 각자 맡은 구역을 읽는다",
      text: "구역 하나는 워커 한 대만 맡습니다.",
      nodes: { w1: { lines: ["묶음: 3건"] }, w2: { lines: ["묶음: 3건"] } },
      tokens: [...row(["a", "b", "c"], "w1"), ...row(["d", "e", "f"], "w2")],
    },
    {
      title: "메모리에서 먼저 합친다",
      text: "이벤트마다 DB에 쓰지 않습니다. 같은 고객, 모델, 토큰 종류, 요청 시(時)끼리 더해 한 값으로 만듭니다.",
      why: "실제 묶음은 최대 2,000건입니다. 그것이 몇 행의 더하기로 줄어들어, DB 쓰기 횟수가 유입량을 따라가지 않습니다.",
      nodes: { w1: { state: "합침", tone: "accent", lines: ["100 + 100 + 100 = 300"] }, w2: { state: "합침", tone: "accent", lines: ["100 + 100 + 100 = 300"] } },
      tokens: [
        t("a", "a", "w1", 0, "lost"),
        t("b", "b", "w1", 0, "lost"),
        t("c", "c", "w1", 0, "lost"),
        t("d", "d", "w2", 0, "lost"),
        t("e", "e", "w2", 0, "lost"),
        t("f", "f", "w2", 0, "lost"),
        t("s1", "Σ", "w1", 0, "sum"),
        t("s2", "Σ", "w2", 0, "sum"),
      ],
    },
    {
      title: "구역 번호가 붙은 자기 행에만 더한다",
      text: "워커 1은 구역 0의 행에, 워커 2는 구역 1의 행에 더합니다. 같은 고객이지만 서로 다른 행입니다.",
      why: "행이 하나였다면 두 워커가 그 행의 잠금에서 줄을 섭니다. 대형 고객일수록 심해집니다. 행을 구역으로 나누면 워커끼리 기다릴 일이 없습니다.",
      nodes: {
        w1: { state: "정상", tone: "ok", lines: ["묶음: 없음"] },
        w2: { state: "정상", tone: "ok", lines: ["묶음: 없음"] },
        r0: { state: "+300", tone: "accent", lines: ["고객 X · 300"] },
        r1: { state: "+300", tone: "accent", lines: ["고객 X · 300"] },
      },
      tokens: [t("s1", "Σ", "r0", 0, "sum"), t("s2", "Σ", "r1", 0, "sum")],
    },
    {
      title: "읽을 때 합친다",
      text: "청구와 화면은 구역별 행을 SUM으로 합쳐 읽습니다. 덧셈은 순서와 상관없어서 나눠 더한 뒤 합쳐도 값이 같습니다.",
      nodes: { r0: { state: "정상", tone: "ok" }, r1: { state: "정상", tone: "ok" }, sum: { state: "600", tone: "accent", lines: ["SUM = 300 + 300 = 600"] } },
      tokens: [t("s1", "Σ", "sum", 0, "sum"), t("s2", "Σ", "sum", 1, "sum")],
    },
  ],
};

// ---------------------------------------------------------------- 원본 대사
const reconcile: Scene = {
  height: 560,
  nodes: [
    { id: "queue", title: "큐", x: 210, y: 10, w: 300 },
    { id: "worker", title: "워커 (집계하는 길)", x: 60, y: 150, w: 280 },
    { id: "archiver", title: "보관 프로그램 (원본의 길)", x: 380, y: 150, w: 280 },
    { id: "usage", title: "DB · 집계", x: 60, y: 300, w: 280 },
    { id: "archive", title: "원본 보관소", x: 380, y: 300, w: 280 },
    { id: "recon", title: "대사", x: 210, y: 450, w: 300 },
  ],
  edges: [
    ["queue", "worker"],
    ["queue", "archiver"],
    ["worker", "usage"],
    ["archiver", "archive"],
    ["usage", "recon"],
    ["archive", "recon"],
  ],
  frames: [
    {
      title: "큐에 세 건이 있다",
      text: "한 건이 토큰 100개라고 합시다.",
      nodes: { usage: { lines: ["합계 = 0"] }, archive: { lines: ["파일: 없음"] }, recon: { state: "아직 안 함", tone: "dim", lines: [] } },
      tokens: row(["A", "B", "C"], "queue"),
    },
    {
      title: "두 길이 같은 큐를 따로 읽는다",
      text: "워커와 보관 프로그램은 코드도, 읽는 위치를 적는 곳도 다릅니다.",
      why: "같은 코드로 만든 두 값은 같은 곳에서 같이 틀립니다. 정답지는 다른 길로 만들어야 비교가 뜻이 있습니다.",
      nodes: { worker: { lines: ["묶음: A, B, C"] }, archiver: { lines: ["그대로 받아 적는다"] } },
      tokens: [...row(["A", "B", "C"], "worker"), ...row(["A′", "B′", "C′"], "archiver")],
    },
    {
      title: "한쪽은 더하고, 한쪽은 그대로 쌓는다",
      text: "워커는 합쳐서 집계에 더합니다. 보관 프로그램은 이벤트를 고치지 않고 도착 날짜별 파일로 쌓습니다.",
      nodes: {
        worker: { lines: ["묶음: 없음"] },
        usage: { lines: ["합계 = 300"] },
        archive: { lines: ["도착 날짜별 파일: 3건"] },
      },
      tokens: [t("S", "Σ", "usage", 0, "sum"), ...row(["A′", "B′", "C′"], "archive")],
    },
    {
      title: "대사: 원본을 따로 더해 집계와 비교한다",
      text: "두 길이 큐의 끝까지 읽었을 때만 비교합니다. 원본을 event_id로 한 번씩만 세어 더하면 300, 집계도 300입니다.",
      nodes: { recon: { state: "MATCHED", tone: "accent", lines: ["원본 300 = 집계 300"] } },
      tokens: [t("S", "Σ", "usage", 0, "sum"), ...row(["A′", "B′", "C′"], "archive")],
    },
    {
      title: "집계가 토큰 1개만큼 틀렸다면",
      text: "원본 300, 집계 301입니다. 어느 고객의 어느 모델에서 얼마나 다른지 남기고, 그 달은 마감되지 않습니다.",
      why: "집계만 봐서는 301이 틀린 값인지 알 수 없습니다. 틀린 숫자로 청구서가 나가기 전에 멈추는 것이 대사의 역할입니다.",
      nodes: { usage: { state: "틀림", tone: "warn", lines: ["합계 = 301"] }, recon: { state: "MISMATCHED", tone: "warn", lines: ["원본 300 ≠ 집계 301", "마감 거절"] } },
      tokens: [t("S", "Σ", "usage", 0, "sum"), ...row(["A′", "B′", "C′"], "archive")],
    },
    {
      title: "바로잡히면 다시 맞는다",
      text: "집계가 300으로 돌아오면 대사가 다시 맞고, 그때 마감할 수 있습니다.",
      nodes: { usage: { state: "정상", tone: "ok", lines: ["합계 = 300"] }, recon: { state: "MATCHED", tone: "accent", lines: ["원본 300 = 집계 300"] } },
      tokens: [t("S", "Σ", "usage", 0, "sum"), ...row(["A′", "B′", "C′"], "archive")],
    },
  ],
};

// ---------------------------------------------------------------- 월 마감과 이월
const close: Scene = {
  height: 560,
  nodes: [
    { id: "worker", title: "워커", x: 210, y: 10, w: 300 },
    { id: "jan", title: "1월 집계", x: 60, y: 150, w: 280 },
    { id: "feb", title: "2월 집계", x: 380, y: 150, w: 280 },
    { id: "check", title: "마감 확인", x: 210, y: 300, w: 300 },
    { id: "ijan", title: "1월 청구서", x: 60, y: 450, w: 280 },
    { id: "ifeb", title: "2월 청구서", x: 380, y: 450, w: 280 },
  ],
  edges: [
    ["worker", "jan"],
    ["worker", "feb"],
    ["jan", "check"],
    ["feb", "check"],
    ["check", "ijan"],
    ["check", "ifeb"],
  ],
  frames: [
    {
      title: "1월에 끝난 호출이 1월에 쌓인다",
      text: "정답표의 고객 A입니다. 1월의 금액은 반올림하지 않은 22.087입니다. 2월에도 0.8이 있습니다.",
      nodes: {
        jan: { state: "열림", lines: ["22.087"] },
        feb: { state: "열림", lines: ["0.8"] },
        check: { state: "대기", tone: "dim", lines: [] },
        ijan: { state: "아직 없음", tone: "dim", lines: [] },
        ifeb: { state: "아직 없음", tone: "dim", lines: [] },
      },
      tokens: [...row(["1", "2", "4", "6"], "jan"), t("7", "7", "feb", 0)],
    },
    {
      title: "1월 마감을 요청한다",
      text: "1월의 행을 잠급니다. 유예 2시간이 지났는지, 워커와 보관소가 다 읽었는지, 단가를 찾지 못한 사용량이 없는지 봅니다. 그다음 사용량 대사와 금액 재계산을 통과해야 합니다.",
      nodes: { jan: { state: "잠금", tone: "warn" }, check: { state: "확인 중", tone: "ok", lines: ["대사: 맞음", "금액 재계산: 맞음"] } },
      tokens: [...row(["1", "2", "4", "6"], "jan"), t("7", "7", "feb", 0)],
    },
    {
      title: "닫고 청구서를 만든다",
      text: "22.087을 마지막에 한 번만 반올림해 22원입니다. 여기서부터 1월의 집계와 청구서는 고치지 않습니다.",
      why: "하나라도 걸리면 아무것도 바꾸지 않고 이유를 돌려줍니다. 확인되지 않은 숫자로 청구서를 내지 않기 위해서입니다. 줄마다 반올림하면 오차가 쌓이므로 반올림은 한 번입니다.",
      nodes: { jan: { state: "마감", tone: "dead", lines: ["22.087 (바뀌지 않는다)"] }, check: { state: "통과", tone: "accent" }, ijan: { state: "발행", tone: "accent", lines: ["22.087 → 22원"] } },
      tokens: [...row(["1", "2", "4", "6"], "ijan"), t("7", "7", "feb", 0)],
    },
    {
      title: "마감 뒤에 1월 사용량이 도착한다",
      text: "1월에 끝난 호출 L이 늦게 왔습니다. 워커는 저장할 때 1월의 상태를 읽고, 마감된 것을 봅니다.",
      nodes: { worker: { lines: ["1월은 마감됨", "다음 열린 달을 찾는다"] }, check: { state: "대기", tone: "dim", lines: [] } },
      tokens: [...row(["1", "2", "4", "6"], "ijan"), t("7", "7", "feb", 0), t("L", "L", "worker", 0, "late")],
    },
    {
      title: "다음 열린 달로 넘긴다",
      text: "L은 1월에 쓴 것으로 기록되지만 청구할 달은 2월입니다. 금액 2.2는 요청한 시각의 단가로 계산합니다. 1월의 집계와 청구서는 그대로입니다.",
      why: "마감한 달의 숫자가 바뀌면 고객이 받은 청구서와 기록이 어긋납니다. 그렇다고 버리면 쓴 만큼 청구하지 못합니다. 그래서 건드리지 않고 다음 달에 싣습니다.",
      nodes: { worker: { lines: [] }, feb: { lines: ["0.8", "이월된 1월분 2.2"] } },
      tokens: [...row(["1", "2", "4", "6"], "ijan"), t("7", "7", "feb", 0), t("L", "L", "feb", 1, "late")],
    },
    {
      title: "2월을 마감한다",
      text: "2월 청구서에는 2월분 0.8과 이월된 1월분 2.2가 따로 보입니다. 합쳐 3.0, 3원입니다.",
      nodes: { feb: { state: "마감", tone: "dead" }, check: { state: "통과", tone: "accent" }, ifeb: { state: "발행", tone: "accent", lines: ["0.8 + 이월 2.2 = 3원"] } },
      tokens: [...row(["1", "2", "4", "6"], "ijan"), t("7", "7", "ifeb", 0), t("L", "L", "ifeb", 1, "late")],
    },
  ],
};

// ---------------------------------------------------------------- 번복과 환불
const reversal: Scene = {
  height: 560,
  nodes: [
    { id: "invoice", title: "2월 청구서 (고객 B)", x: 60, y: 10, w: 280 },
    { id: "archive", title: "원본 보관소", x: 380, y: 10, w: 280 },
    { id: "adjust", title: "차감 기록", x: 210, y: 150, w: 300 },
    { id: "refund", title: "환불 기록", x: 210, y: 300, w: 300 },
    { id: "pg", title: "결제 회사", x: 210, y: 450, w: 300 },
  ],
  edges: [
    ["invoice", "adjust"],
    ["archive", "adjust"],
    ["adjust", "refund"],
    ["refund", "pg"],
  ],
  frames: [
    {
      title: "청구서가 나갔고 돈도 받았다",
      text: "고객 B의 2월 청구서는 94.2, 94원입니다. 이미 받았습니다. 그런데 4번 호출이 다른 event_id로 한 번 더 들어와 두 번 청구됐습니다.",
      nodes: {
        invoice: { state: "94원 받음", lines: ["94.2 → 94원"] },
        archive: { lines: ["이벤트 원본"] },
        adjust: { state: "없음", tone: "dim", lines: [] },
        refund: { state: "없음", tone: "dim", lines: [] },
        pg: { lines: ["받은 돈 94원"] },
      },
      tokens: [t("3", "3", "invoice", 0), t("4", "4", "invoice", 1), t("4x", "4′", "invoice", 2, "dup")],
    },
    {
      title: "번복할 호출의 금액을 다시 계산한다",
      text: "event_id가 달라 중복 방지로는 걸러지지 않았습니다. 원본 보관소에서 그 이벤트를 찾아 요청한 시각의 단가로 계산하면 8.1입니다.",
      nodes: { archive: { state: "찾음", tone: "accent", lines: ["evt_b_4_again = 8.1"] } },
      tokens: [t("3", "3", "invoice", 0), t("4", "4", "invoice", 1), t("4x", "4′", "archive", 0, "dup")],
    },
    {
      title: "고치지 않고 차감 기록을 더한다",
      text: "청구서 94원은 그대로 둡니다. 차감 8.1을 따로 적고, 94.2 - 8.1 = 86.1을 다시 한 번 반올림한 86원이 맞는 청구액입니다. 받은 94원과의 차이 8원을 환불할 것으로 적습니다. 한 트랜잭션입니다.",
      why: "DB의 숫자를 직접 고치면 누가 언제 왜 고쳤는지 남지 않습니다. 마감한 달은 바뀌지 않는다는 원칙도 깨집니다.",
      nodes: {
        archive: { state: "정상", tone: "ok" },
        adjust: { state: "추가", tone: "accent", lines: ["-8.1 (같은 호출이 두 번)", "맞는 청구액 86원"] },
        refund: { state: "환불 예정", tone: "ok", lines: ["8원 · 멱등키 K"] },
      },
      tokens: [t("3", "3", "invoice", 0), t("4", "4", "invoice", 1), t("4x", "4′", "adjust", 0, "dup"), t("r", "8", "refund", 0, "sum")],
    },
    {
      title: "바로 환불을 요청한다",
      text: "다음 달 청구에서 빼 주지 않고 지금 돌려줍니다. 요청에는 멱등키 K를 붙입니다.",
      why: "다음 달까지 고객의 돈을 쥐고 있으면 고객이 손해 보지 않는다는 원칙이 깨집니다. 고객이 다음 달에 쓰지 않으면 돌려줄 길도 없습니다.",
      nodes: { adjust: { state: "기록됨", tone: "ok" }, refund: { state: "요청 중" }, pg: { state: "환불 처리", tone: "accent", lines: ["받은 돈 94원", "환불 8원"] } },
      tokens: [t("3", "3", "invoice", 0), t("4", "4", "invoice", 1), t("4x", "4′", "adjust", 0, "dup"), t("r", "8", "pg", 0, "sum")],
    },
    {
      title: "응답을 잃어버렸다면",
      text: "결제 회사는 환불을 했는데 그 답이 돌아오지 않았습니다. 이쪽에서는 됐는지 안 됐는지 모릅니다.",
      why: "여기서 그냥 한 번 더 보내면 두 번 환불됩니다. 바깥 시스템을 부르는 일은 DB 트랜잭션에 묶을 수 없어서, 먼저 적고, 부르고, 결과를 적습니다.",
      nodes: { refund: { state: "결과 모름", tone: "warn", lines: ["8원 · 멱등키 K", "답이 오지 않았다"] }, pg: { state: "정상", tone: "ok" } },
      tokens: [t("3", "3", "invoice", 0), t("4", "4", "invoice", 1), t("4x", "4′", "adjust", 0, "dup"), t("r", "8", "pg", 0, "sum")],
    },
    {
      title: "같은 멱등키로 다시 묻는다",
      text: "5초 뒤 같은 키 K로 다시 보냅니다. 결제 회사는 한 번만 환불하고 처음의 결과를 돌려줍니다. 환불 완료로 적습니다.",
      nodes: { refund: { state: "환불 완료", tone: "accent", lines: ["8원 · 멱등키 K", "한 번만 환불됐다"] } },
      tokens: [t("3", "3", "invoice", 0), t("4", "4", "invoice", 1), t("4x", "4′", "adjust", 0, "dup"), t("r", "8", "pg", 0, "sum")],
    },
    {
      title: "남은 기록",
      text: "청구서는 94원 그대로, 차감 8.1, 환불 8원입니다. 무엇이 왜 바뀌었는지가 모두 남아 있습니다.",
      nodes: { invoice: { state: "그대로", tone: "ok" }, refund: { state: "환불 완료", tone: "ok" }, pg: { lines: ["받은 돈 94원", "환불 8원 · 남은 86원"] } },
      tokens: [t("3", "3", "invoice", 0), t("4", "4", "invoice", 1), t("4x", "4′", "adjust", 0, "dup"), t("r", "8", "pg", 0, "sum")],
    },
  ],
};

// ---------------------------------------------------------------- 토스 결제
const toss: Scene = {
  height: 560,
  nodes: [
    { id: "browser", title: "브라우저", x: 210, y: 10, w: 300 },
    { id: "server", title: "서버", x: 210, y: 150, w: 300 },
    { id: "db", title: "DB · payments", x: 210, y: 300, w: 300 },
    { id: "toss", title: "토스페이먼츠 (테스트 모드)", x: 210, y: 450, w: 300 },
  ],
  edges: [
    ["browser", "server"],
    ["server", "db"],
    ["db", "toss"],
  ],
  frames: [
    {
      title: "결제를 시작한다",
      text: "고객 B의 1월 64원은 최소 결제 금액 100원에 못 미쳐 받지 않고 두었습니다. 2월 94원과 합치면 158원이라 이제 받습니다.",
      nodes: {
        browser: { lines: ["\"158원 결제하기\""] },
        server: { state: "받을 돈 계산", lines: ["64 + 94 = 158원"] },
        db: { lines: ["주문 없음"] },
        toss: { state: "대기", tone: "dim", lines: [] },
      },
      tokens: [t("o", "주문", "server", 0, "sum")],
    },
    {
      title: "주문을 먼저 적는다",
      text: "금액은 서버가 정합니다. 끝나지 않은 결제는 고객마다 하나만 있도록 DB가 막습니다.",
      nodes: { db: { state: "REQUESTED", tone: "accent", lines: ["주문 158원"] } },
      tokens: [t("o", "주문", "db", 0, "sum")],
    },
    {
      title: "브라우저가 토스 결제창을 연다",
      text: "카드 정보는 토스 창에만 들어갑니다. 이 서버는 보지 않습니다. 승인하면 결제 키, 주문 번호, 금액이 주소에 붙어 돌아옵니다.",
      nodes: { browser: { state: "결제창", tone: "accent", lines: ["결제 키, 주문 번호, 158원"] }, toss: { state: "인증됨", tone: "ok", lines: ["아직 돈은 움직이지 않았다"] } },
      tokens: [t("o", "주문", "db", 0, "sum"), t("k", "키", "browser", 0)],
    },
    {
      title: "돌아온 금액을 서버의 기록과 맞춰 본다",
      text: "브라우저를 거쳐 온 158원이 적어 둔 주문의 158원과 같은지 봅니다. 같으면 CONFIRMING으로 먼저 적습니다.",
      why: "금액이 브라우저를 거쳐 돌아오므로 그대로 믿을 수 없습니다. 다르면 승인하지 않습니다. 부르기 전에 먼저 적어 두어야 중간에 끊겨도 이어 갈 수 있습니다.",
      nodes: { browser: { state: "정상", tone: "ok" }, server: { state: "대조", tone: "accent", lines: ["158원 = 158원"] }, db: { state: "CONFIRMING", lines: ["주문 158원 · 결제 키"] } },
      tokens: [t("o", "주문", "db", 0, "sum"), t("k", "키", "server", 0)],
    },
    {
      title: "토스에 승인을 요청한다",
      text: "이때 실제로 결제가 확정됩니다.",
      nodes: { server: { state: "승인 요청", tone: "ok" }, toss: { state: "승인함", tone: "accent", lines: ["158원 결제 완료"] } },
      tokens: [t("o", "주문", "db", 0, "sum"), t("k", "키", "toss", 0)],
    },
    {
      title: "승인의 답을 받지 못했다면",
      text: "토스는 결제를 끝냈는데 답이 돌아오지 않았습니다. 받은 것인지 못 받은 것인지 모릅니다.",
      why: "받지 못한 것으로 적으면 고객은 돈을 냈는데 청구서는 미납으로 남습니다. 승인을 다시 보내는 대신 실제 상태를 조회합니다.",
      nodes: { server: { state: "결과 모름", tone: "warn", lines: ["답이 오지 않았다"] }, db: { state: "CONFIRMING", tone: "warn" } },
      tokens: [t("o", "주문", "db", 0, "sum"), t("k", "키", "toss", 0)],
    },
    {
      title: "조회해서 확인한다",
      text: "토스에 그 결제를 조회하면 결제 완료, 158원, 같은 주문 번호입니다. 받은 것으로 적고, 158원을 1월 청구서에 64원, 2월 청구서에 94원으로 나눠 적습니다.",
      nodes: { server: { state: "확인됨", tone: "accent", lines: ["조회: 결제 완료 158원"] }, db: { state: "PAID", tone: "accent", lines: ["1월 64원 · 2월 94원"] } },
      tokens: [t("o", "주문", "db", 0, "sum"), t("k", "키", "toss", 0)],
    },
  ],
};

export const scenes: Record<string, Scene> = {
  intake,
  dedupe,
  failover,
  aggregation,
  reconcile,
  close,
  reversal,
  toss,
};
