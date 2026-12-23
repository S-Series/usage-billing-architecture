import { everyWhileWatching, serverWanted, wantServer } from "./watching";
import { useEffect, useRef, useState, type ReactNode } from "react";
import { getOverview, post, type Overview } from "./api";
import { Link } from "./router";

type Key = "peak" | "failover" | "duplicate" | "reconcile";
type Outcome = { ok: boolean; lines: string[] };

const n = (v: number) => v.toLocaleString("ko-KR");
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
const PEAK = 20000;
const DURING_FAILOVER = 5000;

/** 주인이 없는 구역의 수. 살아 있는 워커 누구도 맡지 않은 구역이다. */
function orphans(d: Overview): number {
  return d.queue.partitions.filter((p) => !d.worker.workers.some((w) => w.running && w.partitions.includes(p.partition))).length;
}

const PROBLEMS: {
  key: Key;
  worry: string;
  answer: string;
  how: string;
  button: string;
  does: string;
  more: { to: string; label: string }[];
}[] = [
  {
    key: "peak",
    worry: "사용량이 한꺼번에 몰리면 일부가 빠지지 않을까?",
    answer: "큐가 먼저 받아 두고, 워커는 자기 속도로 따라잡습니다.",
    how: "받았다는 답은 큐에 안전하게 적힌 뒤에만 보냅니다. 받지 못했으면 받지 못했다고 답해 보낸 쪽이 다시 보내게 합니다.",
    button: `${n(PEAK)}건 한꺼번에 보내 보기`,
    does: `실제 이벤트 ${n(PEAK)}건을 수집 서버로 보냅니다.`,
    more: [{ to: "/why/intake", label: "접수와 큐" }, { to: "/why/aggregation", label: "집계와 병목" }],
  },
  {
    key: "failover",
    worry: "처리하던 서버가 죽으면 그 사이 사용량은?",
    answer: "다른 워커가 죽은 워커의 책갈피부터 이어 읽습니다.",
    how: "어디까지 읽었는지를 합계와 같은 트랜잭션으로 DB에 적습니다. 그래서 이어받은 워커가 빠뜨리지도 두 번 더하지도 않습니다.",
    button: "워커 한 대 죽여 보기",
    does: `워커 2를 죽이고 그 사이 ${n(DURING_FAILOVER)}건을 보낸 뒤, 다시 살립니다.`,
    more: [{ to: "/why/failover", label: "워커 장애와 인계" }],
  },
  {
    key: "duplicate",
    worry: "같은 사용량이 두 번 청구되지 않을까?",
    answer: "같은 event_id는 한 번만 더합니다. 그래도 잘못 청구됐다면 바로 환불합니다.",
    how: "보낸 쪽이 다시 보내도 DB가 같은 event_id를 받아 주지 않습니다. 마감한 청구서는 고치지 않고 차감 기록을 남긴 뒤 그 자리에서 환불합니다.",
    button: "같은 이벤트 다시 보내 보기",
    does: "정답표 7건을 보내고, 똑같은 7건을 한 번 더 보냅니다.",
    more: [{ to: "/why/dedupe", label: "중복 방지" }, { to: "/why/reversal", label: "번복과 환불" }],
  },
  {
    key: "reconcile",
    worry: "청구한 숫자가 맞다는 걸 어떻게 믿지?",
    answer: "받은 원본을 따로 보관하고, 다시 더해 집계와 맞춰 본 뒤에만 마감합니다.",
    how: "원본 보관은 워커와 따로 큐를 읽습니다. 하나라도 다르면 그 달은 마감되지 않습니다.",
    button: "집계를 몰래 고쳐 보기",
    does: "집계 한 행에 토큰 1개를 몰래 더하고 대사를 돌린 뒤, 되돌립니다.",
    more: [{ to: "/why/reconcile", label: "원본 대사" }, { to: "/why/close", label: "월 마감과 이월" }],
  },
];

/**
 * 첫 화면. 고객사의 고민에서 시작해, 고민마다 그 사고를 실제로 일으켜 본다.
 * 시연은 운영 화면의 조작과 같은 서버 기능을 부르고, 결과는 서버가 읽어 준 값만 보인다.
 */
export default function Landing() {
  const [data, setData] = useState<Overview | null>(null);
  const [offline, setOffline] = useState(false);
  const [wanted, setWanted] = useState(serverWanted);
  const [running, setRunning] = useState<Key | null>(null);
  const [step, setStep] = useState<string>("");
  const [outcomes, setOutcomes] = useState<Partial<Record<Key, Outcome>>>({});
  const alive = useRef(true);

  const read = async () => {
    const d = await getOverview();
    if (alive.current) setData(d);
    return d;
  };

  useEffect(() => {
    alive.current = true;
    if (!wanted) return;
    const tick = () =>
      read().then(
        () => setOffline(false),
        () => setOffline(true),
      );
    tick();
    const stop = everyWhileWatching(tick, 1000);
    return () => {
      alive.current = false;
      stop();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [wanted]);

  /** 조건이 맞을 때까지 0.3초마다 서버의 값을 다시 읽는다. */
  const until = async (ok: (d: Overview) => boolean, timeoutMs: number, watch?: (d: Overview) => void) => {
    const end = Date.now() + timeoutMs;
    for (;;) {
      const d = await read();
      watch?.(d);
      if (ok(d)) return d;
      if (Date.now() > end) throw new Error("기다리는 시간 안에 끝나지 않았습니다");
      await sleep(300);
    }
  };
  const settled = (d: Overview) => d.queue.waiting === 0 && d.archive.behind === 0;

  const demos: Record<Key, () => Promise<string[]>> = {
    peak: async () => {
      const before = await read();
      setStep("보내는 중");
      await post("/v1/demo/bulk", { count: PEAK });
      let most = 0;
      const d = await until(
        (x) => !!x.bulk && x.bulk.runId !== before.bulk?.runId && (x.bulk.state === "DONE" || x.bulk.state === "TIMED_OUT"),
        120000,
        (x) => {
          most = Math.max(most, x.queue.waiting);
          if (x.bulk?.state === "CATCHING_UP") setStep("워커가 따라잡는 중");
        },
      );
      const b = d.bulk!;
      return [
        `${n(b.accepted)}건을 ${b.sendSeconds ?? "?"}초에 받았습니다${b.notAccepted > 0 ? ` (받지 못했다고 답한 것 ${n(b.notAccepted)}건)` : ""}.`,
        `큐에 많게는 ${n(most)}건까지 쌓였습니다 (0.3초마다 읽은 값 가운데 가장 큰 것).`,
        `${b.totalSeconds ?? "?"}초 만에 모두 반영됐고, 지금 큐에 기다리는 것은 ${n(d.queue.waiting)}건입니다.`,
      ];
    },
    failover: async () => {
      const first = await read();
      if (first.worker.workers.length < 2) throw new Error("워커가 두 대 이상일 때 해 볼 수 있습니다");
      try {
        setStep("워커 2를 죽임");
        await post("/v1/demo/worker/2/kill");
        const killedAt = Date.now();
        await post("/v1/demo/bulk", { count: DURING_FAILOVER });
        await until((d) => orphans(d) > 0, 4000).catch(() => null);
        setStep("주인 없는 구역을 다른 워커가 이어받기를 기다리는 중");
        await until((d) => orphans(d) === 0, 90000);
        const seconds = (Date.now() - killedAt) / 1000;
        setStep("쌓인 것을 따라잡는 중");
        const caught = await until((d) => d.queue.waiting === 0 && d.bulk?.state !== "SENDING", 120000);
        setStep("워커 2를 다시 켜는 중");
        await post("/v1/demo/worker/2/start");
        const back = await until((d) => (d.worker.workers[1]?.partitions.length ?? 0) > 0, 60000);
        return [
          `워커 2가 죽고 약 ${seconds.toFixed(1)}초 뒤 남은 워커가 그 구역을 이어받았습니다.`,
          `그 사이 보낸 ${n(caught.bulk?.accepted ?? 0)}건을 포함해, 큐에 접수된 ${n(caught.queue.accepted)}건과 읽고 지나간 ${n(caught.queue.consumed)}건이 같습니다.`,
          `워커 2는 되살아나 ${back.worker.workers[1].partitions.join(", ")}번 구역을 다시 맡았습니다.`,
        ];
      } finally {
        // 중간에 실패해도 죽인 워커는 되살려 둔다.
        const now = await read().catch(() => null);
        if (now && now.worker.workers[1] && !now.worker.workers[1].running) await post("/v1/demo/worker/2/start").catch(() => null);
      }
    },
    duplicate: async () => {
      setStep("정답표 7건을 보내는 중");
      await post("/v1/demo/answer-table");
      await sleep(600);
      const a = await until(settled, 60000);
      setStep("똑같은 7건을 다시 보내는 중");
      await post("/v1/demo/answer-table");
      await sleep(600);
      const b = await until(settled, 60000);
      return [
        `똑같은 7건을 다시 보냈고, 중복으로 걸러진 것이 ${n(b.worker.duplicatesDropped - a.worker.duplicatesDropped)}건 늘었습니다.`,
        `청구 대상 토큰은 ${n(a.usage.billableTokens)}개에서 ${n(b.usage.billableTokens)}개로, ${a.usage.billableTokens === b.usage.billableTokens ? "그대로입니다" : "달라졌습니다"}.`,
        "잘못 청구된 것을 환불하는 흐름은 결제 승인이 필요해 운영 화면에서 직접 해 볼 수 있습니다.",
      ];
    },
    reconcile: async () => {
      let d = await read();
      if (d.usage.rowCount === 0) {
        setStep("대조할 사용량을 먼저 넣는 중");
        await post("/v1/demo/answer-table");
        await sleep(600);
      }
      d = await until(settled, 60000);
      type Run = { ingestedDate: string; status: string; diffCount: number; archiveTokens?: number; dbTokens?: number };
      let undone = false;
      try {
        setStep("집계 한 행에 토큰 1개를 몰래 더함");
        const where = (await post("/v1/demo/drift")) as { tenantId?: string; model?: string; error?: string };
        if (where.error) throw new Error("고칠 집계가 없습니다");
        setStep("원본을 다시 더해 집계와 맞춰 보는 중");
        const first = (await post("/v1/reconciliations")) as Run[];
        const bad = first.find((r) => r.status === "MISMATCHED");
        setStep("되돌리고 다시 맞춰 보는 중");
        await post("/v1/demo/drift/undo");
        undone = true;
        const second = (await post("/v1/reconciliations")) as Run[];
        const clean = second.every((r) => r.status === "MATCHED");
        return [
          `${where.tenantId}의 ${where.model} 집계 한 행에 토큰 1개를 몰래 더했습니다.`,
          bad
            ? `대사가 찾아냈습니다. ${bad.ingestedDate} 도착분에서 ${n(bad.diffCount)}곳이 다릅니다${bad.archiveTokens !== undefined && bad.dbTokens !== undefined ? ` (원본 ${n(bad.archiveTokens)}개, 집계 ${n(bad.dbTokens)}개)` : ""}. 이 상태로는 마감되지 않습니다.`
            : "대사가 찾아내지 못했습니다.",
          clean ? "되돌린 뒤 다시 대사하니 모두 일치합니다." : "되돌린 뒤에도 일치하지 않는 날짜가 있습니다.",
        ];
      } finally {
        if (!undone) await post("/v1/demo/drift/undo").catch(() => null);
      }
    },
  };

  const start = async (key: Key) => {
    setRunning(key);
    setStep("");
    setOutcomes((o) => ({ ...o, [key]: undefined }));
    try {
      const lines = await demos[key]();
      setOutcomes((o) => ({ ...o, [key]: { ok: true, lines } }));
    } catch (e) {
      setOutcomes((o) => ({ ...o, [key]: { ok: false, lines: [`해 보지 못했습니다: ${e instanceof Error ? e.message : String(e)}`] } }));
    } finally {
      setRunning(null);
      setStep("");
    }
  };

  const opActive = data?.operation?.state === "RUNNING" || data?.operation?.state === "PAUSED";
  const bulkActive = data?.bulk?.state === "SENDING" || data?.bulk?.state === "CATCHING_UP";
  const blocked = !wanted
    ? "시연 서버는 쓰지 않을 때 꺼 둡니다. 켜면 아래 버튼이 살아납니다."
    : offline || !data
    ? "서버를 깨우는 중입니다. 보통 30초쯤 걸리고, 켜지면 아래 버튼이 살아납니다."
    : !data.demoEnabled
      ? "시연 조작은 서버를 APP_DEMO_ENABLED=true 로 띄웠을 때만 켜집니다."
      : opActive
        ? "운영 시나리오가 돌고 있습니다. 끝난 뒤에 해 볼 수 있습니다."
        : null;

  return (
    <main className="landing">
      <header className="hero">
        <div className="hero-art" aria-hidden="true">
          <i /><i /><i /><i />
        </div>
        <div className="hero-inner">
          <p className="hero-kicker">USAGE-BASED BILLING</p>
          <h1>
            쓴 만큼 정확히 청구합니다.
            <br />
            틀렸다면 고객이 손해 보지 않습니다.
          </h1>
          <p className="hero-sub">
            API를 쓴 만큼 돈을 받는 서비스가 겪는 네 가지 사고를, 받는 순간부터 청구와 환불까지 한 흐름으로 막습니다.
          </p>
          <div className="hero-actions">
            <Link to="/live" className="pill light">
              한 달 운영해 보기 <span>→</span>
            </Link>
            <a href="#worries" className="pill ghost" onClick={(e) => { e.preventDefault(); document.getElementById("worries")?.scrollIntoView({ behavior: "smooth" }); }}>
              사고를 직접 일으켜 보기
            </a>
          </div>
        </div>
        <span className="hero-down" aria-hidden="true" />
      </header>

      <section className="rules">
        <div className="wrap rules-grid">
          {[
            ["받은 것은 잃지 않는다", "받았다는 답은 큐에 적힌 뒤에만"],
            ["한 번 쓴 것은 한 번만 청구한다", "같은 event_id는 DB가 거절"],
            ["맞춰 본 뒤에만 마감한다", "원본을 다시 더해 집계와 대조"],
            ["잘못 받은 돈은 바로 돌려준다", "청구서는 그대로, 차감 기록과 환불"],
          ].map(([title, sub], i) => (
            <div key={title} className="rule">
              <span className="rule-no">0{i + 1}</span>
              <strong>{title}</strong>
              <span className="rule-sub">{sub}</span>
            </div>
          ))}
        </div>
      </section>

      <section className="worries" id="worries">
        <div className="wrap">
          <h2 className="sec-title">네 가지 걱정</h2>
          <p className="sec-sub">설명 대신, 그 사고를 지금 이 서버에서 직접 일으켜 보세요.</p>
          {(!wanted || offline || !data || !data.demoEnabled) && blocked && (
            <p className="land-note">
              {blocked}
              {!wanted && (
                <button
                  className="land-wake"
                  onClick={() => {
                    wantServer();
                    setWanted(true);
                  }}
                >
                  서버 켜기
                </button>
              )}
            </p>
          )}
          <div className="problems">
            {PROBLEMS.map((p, i) => {
              const out = outcomes[p.key];
              const mine = running === p.key;
              return (
                <Reveal key={p.key} className={mine ? "problem running" : "problem"}>
                  <div className="problem-left">
                    <p className="problem-no">0{i + 1}</p>
                    <h3>{p.worry}</h3>
                    <p className="problem-answer">{p.answer}</p>
                    <p className="problem-how">{p.how}</p>
                    <p className="problem-more">
                      {p.more.map((m) => (
                        <Link key={m.to} to={m.to}>
                          {m.label} <span>→</span>
                        </Link>
                      ))}
                      <span className="problem-more-hint">왜, 어떻게, 이게 최선일까</span>
                    </p>
                  </div>
                  <div className="problem-right">
                    <p className="demo-label">직접 해 보기</p>
                    <p className="demo-does">{p.does}</p>
                    <button className="pill solid" disabled={!!blocked || running !== null || bulkActive} title={blocked ?? undefined} onClick={() => start(p.key)}>
                      {mine ? "하는 중…" : p.button}
                    </button>
                    {mine && data && (
                      <div className="problem-live">
                        <span className="pulse" />
                        <span>{step || "시작하는 중"}</span>
                        <span className="live-num">큐에 기다리는 것 {n(data.queue.waiting)}건</span>
                        <span className="live-workers">
                          {data.worker.workers.map((w, k) => (
                            <i key={w.name} className={w.running ? "up" : "down"} title={`워커 ${k + 1}`}>
                              {k + 1}
                            </i>
                          ))}
                        </span>
                      </div>
                    )}
                    {out && (
                      <ul className={out.ok ? "problem-result" : "problem-result failed"}>
                        {out.lines.map((line) => (
                          <li key={line}>{line}</li>
                        ))}
                      </ul>
                    )}
                    {out?.ok && <p className="problem-real">방금 이 서버가 실제로 처리하고 읽어 준 값입니다.</p>}
                  </div>
                </Reveal>
              );
            })}
          </div>
        </div>
      </section>

      <section className="month">
        <div className="wrap">
          <Reveal className="month-card">
            <div className="month-text">
              <p className="hero-kicker">LIVE OPERATION</p>
              <h2>한 달이 통째로 흘러가는 모습</h2>
              <p>
                평소 트래픽, 피크, 워커 장애, 중복, 대사, 월 마감, 늦게 온 사용량의 이월이 약 2분에 차례로 일어납니다. 큐와 워커와
                DB의 지금 숫자가 구조도에 그대로 보입니다.
              </p>
              <Link to="/live" className="pill ghost">
                운영 화면 열기 <span>→</span>
              </Link>
            </div>
            <dl className="month-stats">
              <div>
                <dt>피크 8만 건 접수</dt>
                <dd>2.4~4.8<small>초</small></dd>
              </div>
              <div>
                <dt>죽은 워커의 구역 인계</dt>
                <dd>9.9~13.0<small>초</small></dd>
              </div>
              <div>
                <dt>다시 온 300건 가운데 걸러진 것</dt>
                <dd>300<small>건</small></dd>
              </div>
            </dl>
            <p className="month-source">개발용 PC 한 대에서 운영 시나리오를 네 번 돌려 잰 값입니다 (2026-12-23). 환경이 다르면 달라집니다.</p>
          </Reveal>
        </div>
      </section>

      <footer className="land-footer">
        <div className="wrap">
          <strong>사용량 과금 흐름</strong>
          <nav>
            <Link to="/live">운영 화면</Link>
            <Link to="/why">왜, 어떻게</Link>
            <Link to="/docs">문서</Link>
          </nav>
          <p>
            시연으로 넣은 데이터는 운영 화면의 "대량 전송 기록 지우기"나 "완전 초기화"로 지울 수 있습니다. 결제는 토스페이먼츠
            테스트 모드이고 실제 돈은 움직이지 않습니다.
          </p>
        </div>
      </footer>
    </main>
  );
}

/** 화면에 들어올 때 한 번, 아래에서 살짝 올라오며 나타난다. */
function Reveal(props: { className: string; children: ReactNode }) {
  const ref = useRef<HTMLDivElement>(null);
  const [seen, setSeen] = useState(false);
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    const io = new IntersectionObserver(
      (entries) => {
        if (entries.some((e) => e.isIntersecting)) {
          setSeen(true);
          io.disconnect();
        }
      },
      { threshold: 0.15 },
    );
    io.observe(el);
    return () => io.disconnect();
  }, []);
  return (
    <div ref={ref} className={`${props.className} reveal${seen ? " seen" : ""}`}>
      {props.children}
    </div>
  );
}
