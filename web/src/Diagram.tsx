import { useEffect, useRef, useState, type CSSProperties, type ReactNode } from "react";
import type { Overview } from "./api";
import BestList from "./BestList";
import { bestByStage, bestForOverview } from "./best";
import { Link } from "./router";

export type Rates = {
  /** 구역별로 큐에 들어가는 속도 (건/초). 순서는 구역 번호 순 */
  into: number[];
  /** 구역별로 워커가 읽어 가는 속도 (건/초) */
  outOf: number[];
};

/** 구조도의 단계. 누르면 자세한 숫자와 설명 페이지로 가는 길이 나온다. */
type Stage = "intake" | "queue" | "worker" | "db" | "archive" | "recon" | "close" | "invoice" | "pay";

const W = 820;
const H = 1012;
const n = (v: number) => Math.round(v).toLocaleString("ko-KR");
const short = (v: number) =>
  v >= 100000000 ? `${(v / 100000000).toFixed(1)}억` : v >= 10000 ? `${(v / 10000).toFixed(v >= 100000 ? 0 : 1)}만` : n(v);
const sum = (xs: number[]) => xs.reduce((a, b) => a + b, 0);

/** 점 하나가 나타내는 건수. 가장 빠른 화살표의 점이 4개를 넘지 않게 고른다. */
function dotUnit(maxRate: number): number {
  for (const unit of [1, 10, 100, 1000, 10000]) {
    if (maxRate / unit <= 4) return unit;
  }
  return 100000;
}

/**
 * 실시간 구조도. 숫자와 상태는 모두 서버가 방금 읽은 값이다. 연출로 만든 값은 없다.
 * 움직임이 뜻하는 것: 구역에 차오르는 높이 = 기다리는 건수, 선의 굵기와 점의 수 = 초당 처리량,
 * 구역과 워커를 잇는 선 = 지금 그 구역을 맡은 워커.
 */
export default function Diagram({ data, rates }: { data: Overview; rates: Rates }) {
  const parts = data.queue.partitions;
  const workers = data.worker.workers;
  const anyRunning = data.worker.present && data.worker.running;
  const totalIn = sum(rates.into);
  const totalOut = sum(rates.outOf);
  const [selected, setSelected] = useState<Stage | null>(null);
  // 움직임은 같은 PC에서 브라우저가 CPU를 쓰게 한다. 처리 속도를 잴 때는 끌 수 있다.
  const [still, setStill] = useState(() => localStorage.getItem("diagram-still") === "1");
  const toggleStill = () => {
    localStorage.setItem("diagram-still", still ? "0" : "1");
    setStill(!still);
  };

  // 구역 상자
  const gap = 8;
  const partW = (W - 20 - gap * (parts.length - 1)) / Math.max(1, parts.length);
  const partX = (i: number) => 10 + i * (partW + gap);
  // 워커 상자. 오른쪽에는 같은 큐를 따로 읽는 원본 보관이 선다.
  const wCount = Math.max(1, workers.length);
  const workerArea = 640;
  const workerW = Math.min(220, (workerArea - 12 * (wCount - 1)) / wCount);
  const rowW = wCount * workerW + (wCount - 1) * 12;
  const workerX = (i: number) => 10 + (workerArea - rowW) / 2 + i * (workerW + 12);
  const owner = new Map<number, number>();
  workers.forEach((w, wi) => w.partitions.forEach((p) => owner.set(p, wi)));
  const workerRate = workers.map((w) => sum(w.partitions.map((p) => rates.outOf[parts.findIndex((q) => q.partition === p)] ?? 0)));
  const maxRate = Math.max(0, ...rates.into, ...workerRate);
  const unit = dotUnit(maxRate);
  const flowing = totalIn > 0 || totalOut > 0;

  const waitings = parts.map((p) => p.endOffset - p.bookmark);
  const fullAt = Math.max(1000, ...waitings);
  const closedCount = data.periods.filter((p) => p.status === "CLOSED").length;
  const recon = data.reconciliations.find((r) => r.status === "MISMATCHED") ?? data.reconciliations[0];
  const g = data.gateway;
  const dueTotal = sum(data.accounts.map((a) => a.dueTotal));

  // 구역의 주인이 바뀌면 잠시 표시한다. 앞서 읽은 값과 지금 읽은 값을 견준 것이다.
  const ownerKey = parts.map((p) => `${p.partition}:${owner.get(p.partition) ?? "-"}`).join(",");
  // 마지막으로 알던 주인. 재배정 중에는 잠시 주인이 없으므로, 그 전의 주인과 견준다.
  const lastOwners = useRef<Map<number, number>>(new Map());
  const [moved, setMoved] = useState<Map<number, number>>(new Map());
  useEffect(() => {
    const until = Date.now() + 8000;
    const changed: number[] = [];
    parts.forEach((p) => {
      const now = owner.get(p.partition);
      if (now === undefined) return;
      const before = lastOwners.current.get(p.partition);
      if (before !== undefined && before !== now) changed.push(p.partition);
      lastOwners.current.set(p.partition, now);
    });
    if (changed.length > 0) {
      setMoved((old) => {
        const next = new Map(old);
        changed.forEach((p) => next.set(p, until));
        return next;
      });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [ownerKey]);
  const nowMs = Date.now();
  const justMoved = (partition: number) => (moved.get(partition) ?? 0) > nowMs;

  // 방금 걸러진 중복 건수. 앞서 읽은 값과의 차이다.
  const previousDup = useRef<number | null>(null);
  const [dupJustNow, setDupJustNow] = useState(0);
  useEffect(() => {
    const before = previousDup.current;
    previousDup.current = data.worker.duplicatesDropped;
    setDupJustNow(before === null ? 0 : Math.max(0, data.worker.duplicatesDropped - before));
  }, [data.worker.duplicatesDropped, data.queue.consumed]);

  const bottleneck = findBottleneck(data, waitings, owner);
  const hot = (stage: Stage) => bottleneck?.stage === stage;
  const pick = (stage: Stage) => () => setSelected(selected === stage ? null : stage);

  return (
    <div className={still ? "diagram still" : "diagram"}>
      <p className={bottleneck ? "bottleneck warn" : "bottleneck"}>
        <strong>{bottleneck ? "지금 가장 막힌 곳" : "막힌 곳 없음"}</strong>
        <span>{bottleneck ? bottleneck.text : "큐에 기다리는 건이 없고, 원본 보관도 끝까지 읽었습니다."}</span>
      </p>
      <svg viewBox={`0 0 ${W} ${H}`} role="img" aria-label="시스템 구조와 현재 상태">
        <defs>
          <marker id="arrowhead" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="7" markerHeight="7" orient="auto" markerUnits="userSpaceOnUse">
            <path d="M0,0 L10,5 L0,10 z" className="arrowhead" />
          </marker>
        </defs>

        {/* 수집 서버 → 구역 → 워커 → DB */}
        {parts.map((p, i) => {
          const x = partX(i) + partW / 2;
          const wi = owner.get(p.partition);
          return (
            <g key={p.partition}>
              <Edge x1={410} y1={92} x2={x} y2={140} rate={rates.into[i] ?? 0} unit={unit} max={maxRate} />
              {wi !== undefined && (
                <Edge
                  x1={x}
                  y1={262}
                  x2={workerX(wi) + workerW / 2}
                  y2={330}
                  rate={rates.outOf[i] ?? 0}
                  unit={unit}
                  max={maxRate}
                  moved={justMoved(p.partition)}
                />
              )}
            </g>
          );
        })}
        {workers.map((w, wi) =>
          w.running ? (
            <Edge key={w.name} x1={workerX(wi) + workerW / 2} y1={414} x2={150 + ((wi + 0.5) * 360) / wCount} y2={470} rate={workerRate[wi]} unit={unit} max={maxRate} />
          ) : null,
        )}
        {/* 원본의 길: 같은 큐를 따로 읽는다 */}
        <Edge x1={740} y1={262} x2={740} y2={330} rate={0} unit={unit} max={maxRate} dashed />
        <Edge x1={740} y1={414} x2={740} y2={470} rate={0} unit={unit} max={maxRate} dashed />
        <Edge x1={640} y1={531} x2={670} y2={531} rate={0} unit={unit} max={maxRate} dashed />
        {/* 마감 → 청구서 → 결제 */}
        <Edge x1={330} y1={592} x2={380} y2={650} rate={0} unit={unit} max={maxRate} dashed />
        <Edge x1={740} y1={592} x2={562} y2={676} rate={0} unit={unit} max={maxRate} dashed />
        <Edge x1={410} y1={736} x2={410} y2={790} rate={0} unit={unit} max={maxRate} dashed />
        <Edge x1={410} y1={866} x2={410} y2={920} rate={0} unit={unit} max={maxRate} dashed />
        <text x={592} y={636} className="edge-label">맞아야 마감</text>
        {!anyRunning && (
          <text x={330} y={302} textAnchor="middle" className="edge-label warn">
            워커가 멈춰 있어 큐에서 기다리는 중입니다. 잃어버린 것이 아닙니다.
          </text>
        )}

        <Box x={260} y={12} w={300} h={80} title="수집 서버" state={totalIn > 0 ? "접수 중" : "정상"} tone="ok" onPick={pick("intake")} picked={selected === "intake"}>
          <text x={410} y={66} textAnchor="middle" className="big">{n(data.queue.accepted)}</text>
          <text x={410} y={82} textAnchor="middle" className="small">
            큐에 접수 · 누적{totalIn > 0 ? ` · 초당 ${n(totalIn)}건` : ""}
          </text>
        </Box>

        {parts.map((p, i) => {
          const waiting = waitings[i];
          const held = owner.has(p.partition);
          const state = !held ? "주인 없음" : justMoved(p.partition) ? "넘겨받음" : waiting === 0 ? "정상" : "밀림";
          const tone = !held ? "stop" : waiting === 0 ? "ok" : "busy";
          const x = partX(i);
          const tankH = 62;
          const level = Math.min(1, waiting / fullAt) * tankH;
          return (
            <Box
              key={p.partition}
              x={x}
              y={140}
              w={partW}
              h={122}
              title={`구역 ${p.partition}`}
              state={state}
              tone={tone}
              compact
              hot={hot("queue") && waiting === Math.max(...waitings) && waiting > 0}
              onPick={pick("queue")}
              picked={selected === "queue"}
            >
              {/* 기다리는 건수만큼 아래에서 차오른다 */}
              <rect x={x + 7} y={186} width={partW - 14} height={tankH} rx={5} className="tank" />
              <rect
                x={x + 7}
                width={partW - 14}
                rx={5}
                className={held ? "tank-fill" : "tank-fill stop"}
                style={{ y: `${186 + tankH - level}px`, height: `${level}px` } as CSSProperties}
              />
              <text x={x + partW / 2} y={222} textAnchor="middle" className={waiting > 0 ? "mid warn" : "mid"}>
                {short(waiting)}
              </text>
              <text x={x + partW / 2} y={258} textAnchor="middle" className="tiny">기다림</text>
            </Box>
          );
        })}

        {workers.length === 0 && (
          <Box x={120} y={330} w={400} h={84} title="워커" state="이 서버에서는 꺼짐" tone="stop" onPick={pick("worker")} picked={selected === "worker"} />
        )}
        {workers.map((w, wi) => {
          const x = workerX(wi);
          const state = w.killed ? "죽음" : !w.running ? "멈춤" : workerRate[wi] > 0 ? "처리 중" : "정상";
          const took = w.partitions.some(justMoved);
          return (
            <Box
              key={w.name}
              x={x}
              y={330}
              w={workerW}
              h={84}
              title={`워커 ${wi + 1}`}
              state={took ? "구역을 넘겨받음" : state}
              tone={w.killed ? "dead" : w.running ? (took ? "busy" : "ok") : "stop"}
              compact
              hot={hot("worker") && !w.running}
              onPick={pick("worker")}
              picked={selected === "worker"}
            >
              {w.killed && (
                <path d={`M${x + workerW - 26},${338} l16,16 m0,-16 l-16,16`} className="dead-mark" />
              )}
              <text x={x + 8} y={388} className="small">
                {w.partitions.length > 0 ? `구역 ${w.partitions.join(", ")}` : "맡은 구역 없음"}
              </text>
              <text x={x + 8} y={404} className="small">
                {workerRate[wi] > 0 ? `초당 ${n(workerRate[wi])}건` : w.running ? "기다리는 건 없음" : w.killed ? "응답 없음" : "꺼져 있음"}
              </text>
            </Box>
          );
        })}
        <Box
          x={670}
          y={330}
          w={140}
          h={84}
          title="원본 보관"
          state={!data.archive.running ? "멈춤" : data.archive.behind > 0 ? "밀림" : "정상"}
          tone={!data.archive.running ? "stop" : data.archive.behind > 0 ? "busy" : "ok"}
          compact
          hot={hot("archive")}
          onPick={pick("archive")}
          picked={selected === "archive"}
        >
          <text x={678} y={388} className="small">{n(data.archive.archived)}건 읽음 · 누적</text>
          <text x={678} y={404} className="small">
            {data.archive.behind > 0 ? `${short(data.archive.behind)}건 남음` : "끝까지 읽음"}
          </text>
        </Box>

        <Box x={20} y={470} w={620} h={122} title="PostgreSQL · 한 트랜잭션으로 함께 저장" state="정상" tone="ok" onPick={pick("db")} picked={selected === "db"}>
          {[
            { label: "책갈피 (구역마다)", value: `${n(data.queue.consumed)}번째`, cls: "" },
            { label: "처음 보고 반영 · 누적", value: `${n(data.worker.distinctEvents)}건`, cls: "" },
            {
              label: dupJustNow > 0 ? `중복을 막음 · 방금 +${n(dupJustNow)}` : "중복으로 걸러짐 · 누적",
              value: `${n(data.worker.duplicatesDropped)}건`,
              cls: dupJustNow > 0 ? "blocked" : "",
            },
            { label: "사용량 합계", value: `${short(data.usage.billableTokens)} 토큰`, cls: "" },
          ].map((c, i) => (
            <g key={i} className={c.cls}>
              <rect x={34 + i * 150} y={520} width={140} height={58} rx={8} className="inner" />
              <text x={104 + i * 150} y={544} textAnchor="middle" className="small">{c.label}</text>
              <text x={104 + i * 150} y={566} textAnchor="middle" className="mid">{c.value}</text>
            </g>
          ))}
        </Box>
        <Box
          x={670}
          y={470}
          w={140}
          h={122}
          title="대사"
          state={recon === undefined ? "아직 안 함" : recon.status === "MATCHED" ? "일치" : recon.status === "MISMATCHED" ? "불일치" : "준비 안 됨"}
          tone={recon?.status === "MISMATCHED" ? "busy" : "ok"}
          compact
          hot={hot("recon")}
          onPick={pick("recon")}
          picked={selected === "recon"}
        >
          <text x={740} y={548} textAnchor="middle" className={recon?.status === "MISMATCHED" ? "sign bad" : recon?.status === "MATCHED" ? "sign good" : "sign"}>
            {recon?.status === "MISMATCHED" ? "≠" : recon?.status === "MATCHED" ? "=" : "?"}
          </text>
          <text x={740} y={576} textAnchor="middle" className={recon?.status === "MISMATCHED" ? "small warn" : "small"}>
            {recon === undefined ? "원본과 집계" : recon.status === "MISMATCHED" ? `${n(recon.diffCount)}곳이 다름` : "원본 = 집계"}
          </text>
        </Box>

        <Box x={260} y={650} w={300} h={86} title="월 마감과 이월" state={`${closedCount}개 달 마감`} tone="ok" onPick={pick("close")} picked={selected === "close"}>
          <text x={410} y={708} textAnchor="middle" className="mid">
            마감 {closedCount} · 열림 {data.periods.length - closedCount}
          </text>
        </Box>
        <Box x={260} y={790} w={300} h={76} title="청구서" state={data.invoiceCount > 0 ? `${n(data.invoiceCount)}장 발행` : "아직 없음"} tone="ok" onPick={pick("invoice")} picked={selected === "invoice"}>
          <text x={410} y={846} textAnchor="middle" className="mid">{n(data.invoiceCount)}장</text>
        </Box>
        <Box
          x={260}
          y={920}
          w={300}
          h={84}
          title="결제와 환불"
          state={g === null ? "꺼짐" : g.name === "toss" ? "토스 테스트 모드" : "가짜 결제"}
          tone={g !== null && g.refundsNeedingAttention + g.paymentsNeedingAttention > 0 ? "busy" : "ok"}
          hot={hot("pay")}
          onPick={pick("pay")}
          picked={selected === "pay"}
        >
          <text x={274} y={968} className="small">받을 돈 {n(dueTotal)}원</text>
          <text x={274} y={986} className={g !== null && g.refundsNeedingAttention + g.paymentsNeedingAttention > 0 ? "small warn" : "small"}>
            {g === null
              ? ""
              : g.refundsNeedingAttention + g.paymentsNeedingAttention > 0
                ? `사람이 확인할 것 ${n(g.refundsNeedingAttention + g.paymentsNeedingAttention)}건`
                : g.refunded !== null && g.refunded > 0
                  ? `환불 ${n(g.refunded)}원`
                  : ""}
          </text>
        </Box>
        <g className="pending-box">
          <rect x={20} y={662} width={200} height={50} rx={10} />
          <text x={120} y={683} textAnchor="middle" className="small">깨진 이벤트 격리</text>
          <text x={120} y={702} textAnchor="middle" className="small">준비 중</text>
        </g>
      </svg>

      {selected && <Detail stage={selected} data={data} rates={rates} waitings={waitings} onClose={() => setSelected(null)} />}

      <div className="best-overview">
        <h3>이 구조가 최선일까?</h3>
        <p className="muted">다른 방법과 견준 것입니다. 질문을 누르면 펼쳐집니다. 구조도의 상자를 눌러도 그 단계의 질문이 나옵니다.</p>
        <BestList items={bestForOverview} />
      </div>
      <label className="still-toggle">
        <input type="checkbox" checked={still} onChange={toggleStill} />
        움직임 끄기 (처리 속도를 잴 때). 서버와 브라우저가 한 PC에 있으면 움직이는 그림이 CPU를 나눠 써서 전송 속도가 조금 낮게 나옵니다.
      </label>
      <p className="legend">
        읽고 지나간 {n(data.queue.consumed)}건 = 반영 {n(data.worker.distinctEvents)}건 + 중복으로 걸러짐 {n(data.worker.duplicatesDropped)}건
      </p>
      <p className="muted legend">
        구역에 차오르는 높이는 기다리는 건수입니다(가장 많이 쌓인 구역 또는 1,000건을 가득으로 그립니다). 선의 굵기와 점의 수는 지금의
        처리량입니다. {still ? "" : flowing ? `점 하나 = 초당 ${n(unit)}건. ` : "데이터가 흐를 때만 점이 움직입니다. "}
        구역과 워커를 잇는 선은 지금 그 구역을 맡은 워커이고, 워커가 죽으면 약 10초 뒤 남은 워커로 선이 옮겨 갑니다. 상자를 누르면 자세한
        숫자가 나옵니다.
      </p>
    </div>
  );
}

/** 지금 가장 막힌 곳. 읽은 값만으로 고른다. */
function findBottleneck(data: Overview, waitings: number[], owner: Map<number, number>): { stage: Stage; text: string } | null {
  const parts = data.queue.partitions;
  const orphaned = parts.filter((p) => !owner.has(p.partition));
  if (orphaned.length > 0) {
    const waiting = sum(parts.map((p, i) => (owner.has(p.partition) ? 0 : waitings[i])));
    const names = orphaned.length === parts.length ? "모든 구역" : `구역 ${orphaned.map((p) => p.partition).join(", ")}`;
    return {
      stage: "worker",
      text:
        waiting > 0
          ? `${names}을 맡은 워커가 없어 ${n(waiting)}건이 큐에서 기다립니다. 잃어버린 것은 아닙니다.`
          : `${names}을 맡은 워커가 없습니다. 지금 들어오는 이벤트는 큐에서 기다리게 됩니다.`,
    };
  }
  const worst = Math.max(0, ...waitings);
  if (worst > 0) {
    const i = waitings.indexOf(worst);
    return {
      stage: "queue",
      text: `워커가 따라잡는 중입니다. 큐에 ${n(sum(waitings))}건이 기다리고, 구역 ${parts[i].partition}에 가장 많이(${n(worst)}건) 쌓여 있습니다.`,
    };
  }
  if (!data.archive.running || data.archive.behind > 0) {
    return { stage: "archive", text: `원본 보관이 큐를 ${n(data.archive.behind)}건 덜 읽었습니다. 다 읽어야 대사를 할 수 있습니다.` };
  }
  const mismatched = data.reconciliations.find((r) => r.status === "MISMATCHED");
  if (mismatched) {
    return { stage: "recon", text: `${mismatched.ingestedDate} 도착분의 원본과 집계가 ${n(mismatched.diffCount)}곳에서 다릅니다. 맞을 때까지 마감되지 않습니다.` };
  }
  const g = data.gateway;
  if (g && g.refundsNeedingAttention + g.paymentsNeedingAttention > 0) {
    return { stage: "pay", text: `사람이 확인해야 하는 결제나 환불이 ${n(g.refundsNeedingAttention + g.paymentsNeedingAttention)}건 있습니다.` };
  }
  return null;
}

const STAGE_INFO: Record<Stage, { title: string; why: string; whyTitle: string }> = {
  intake: { title: "수집 서버", why: "intake", whyTitle: "접수와 큐" },
  queue: { title: "큐의 구역", why: "intake", whyTitle: "접수와 큐" },
  worker: { title: "워커", why: "failover", whyTitle: "워커 장애와 인계" },
  db: { title: "PostgreSQL", why: "dedupe", whyTitle: "중복 방지" },
  archive: { title: "원본 보관", why: "reconcile", whyTitle: "원본 대사" },
  recon: { title: "대사", why: "reconcile", whyTitle: "원본 대사" },
  close: { title: "월 마감과 이월", why: "close", whyTitle: "월 마감과 이월" },
  invoice: { title: "청구서", why: "reversal", whyTitle: "번복과 환불" },
  pay: { title: "결제와 환불", why: "toss", whyTitle: "토스 결제" },
};

function Detail(props: { stage: Stage; data: Overview; rates: Rates; waitings: number[]; onClose: () => void }) {
  const { stage, data, rates, waitings } = props;
  const info = STAGE_INFO[stage];
  const rows = detailRows(stage, data, rates, waitings);
  const more: Partial<Record<Stage, { slug: string; title: string }>> = {
    db: { slug: "aggregation", title: "집계와 병목" },
    invoice: { slug: "close", title: "월 마감과 이월" },
    pay: { slug: "reversal", title: "번복과 환불" },
  };
  return (
    <div className="stage-detail">
      <div className="stage-detail-head">
        <strong>{info.title}</strong>
        <span className="why-links">
          <Link to={`/why/${info.why}`}>왜, 어떻게: {info.whyTitle} ›</Link>
          {more[stage] && <Link to={`/why/${more[stage]!.slug}`}>{more[stage]!.title} ›</Link>}
        </span>
        <button onClick={props.onClose}>닫기</button>
      </div>
      <table>
        <tbody>
          {rows.map(([label, value]) => (
            <tr key={label}>
              <th>{label}</th>
              <td className="r">{value}</td>
            </tr>
          ))}
        </tbody>
      </table>
      {bestByStage[stage] && (
        <>
          <p className="best-head">이게 최선일까?</p>
          <BestList items={bestByStage[stage]} />
        </>
      )}
    </div>
  );
}

function detailRows(stage: Stage, data: Overview, rates: Rates, waitings: number[]): [string, string][] {
  const g = data.gateway;
  switch (stage) {
    case "intake":
      return [
        ["큐에 접수된 건수 (큐를 만들거나 초기화한 뒤 누적)", `${n(data.queue.accepted)}건`],
        ["지금 들어오는 속도", `초당 ${n(sum(rates.into))}건`],
      ];
    case "queue":
      return [
        ["큐에서 기다리는 건수", `${n(data.queue.waiting)}건`],
        ...data.queue.partitions.map(
          (p, i): [string, string] => [
            `구역 ${p.partition}`,
            `기다림 ${n(waitings[i])}건 · 들어옴 초당 ${n(rates.into[i] ?? 0)}건 · 나감 초당 ${n(rates.outOf[i] ?? 0)}건`,
          ],
        ),
      ];
    case "worker":
      return data.worker.workers.map((w, i): [string, string] => [
        `워커 ${i + 1}`,
        `${w.killed ? "죽음" : w.running ? "동작 중" : "멈춤"} · ${w.partitions.length > 0 ? `구역 ${w.partitions.join(", ")}` : "맡은 구역 없음"}`,
      ]);
    case "db":
      return [
        ["읽고 지나간 건수 (책갈피의 합)", `${n(data.queue.consumed)}건`],
        ["처음 보고 반영한 건수 (누적. 뒤에 지운 기록도 포함)", `${n(data.worker.distinctEvents)}건`],
        ["중복으로 걸러진 건수 (누적)", `${n(data.worker.duplicatesDropped)}건`],
        ["청구 대상 토큰", `${n(data.usage.billableTokens)} 토큰`],
        ["실패한 호출의 토큰 (청구하지 않음)", `${n(data.usage.failedTokens)} 토큰`],
        ["집계 행 수", `${n(data.usage.rowCount)}행`],
      ];
    case "archive":
      return [
        ["보관한 건수", `${n(data.archive.archived)}건`],
        ["아직 읽지 못한 건수", `${n(data.archive.behind)}건`],
        ["크기", `${(data.archive.sizeBytes / 1048576).toFixed(1)} MB`],
      ];
    case "recon":
      return data.reconciliations.length === 0
        ? [["대사", "아직 하지 않음"]]
        : data.reconciliations.slice(0, 5).map((r): [string, string] => [
            `${r.ingestedDate} 도착분`,
            r.status === "MATCHED"
              ? `일치 · 원본 ${n(r.archiveTokens)} = 집계 ${n(r.dbTokens)} 토큰`
              : r.status === "MISMATCHED"
                ? `불일치 ${n(r.diffCount)}곳 · 원본 ${n(r.archiveTokens)}, 집계 ${n(r.dbTokens)} 토큰`
                : `비교할 수 없음 (${r.reason ?? ""})`,
          ]);
    case "close":
      return data.periods.length === 0
        ? [["청구 구간", "아직 없음"]]
        : data.periods.map((p): [string, string] => [
            p.periodId,
            `${p.status === "CLOSED" ? "마감" : "열림"} · 청구서 ${n(p.invoices)}장 · ${n(p.invoicedTotal)}원${p.carriedInTokens > 0 ? ` · 이월받은 ${n(p.carriedInTokens)} 토큰` : ""}`,
          ]);
    case "invoice":
      return [
        ["발행한 청구서", `${n(data.invoiceCount)}장`],
        ["번복이 있는 청구서", `${n(data.settlements.filter((s) => s.adjustments.length > 0).length)}장`],
      ];
    case "pay":
      return [
        ["결제 회사", g === null ? "꺼짐" : g.name === "toss" ? "토스페이먼츠 테스트 모드" : "가짜 결제"],
        ["최소 결제 금액", g === null ? "-" : `${n(g.minimumAmount)}원`],
        ...data.accounts.map((a): [string, string] => [
          a.tenantId,
          `받을 돈 ${n(a.dueTotal)}원${a.payable ? "" : a.dueTotal > 0 ? " (최소 금액 미만이라 다음 달과 합쳐 받음)" : ""}`,
        ]),
        ["사람이 확인할 결제", g === null ? "-" : `${n(g.paymentsNeedingAttention)}건`],
        ["사람이 확인할 환불", g === null ? "-" : `${n(g.refundsNeedingAttention)}건`],
      ];
  }
}

function Box(props: {
  x: number;
  y: number;
  w: number;
  h: number;
  title: string;
  state: string;
  tone: "ok" | "busy" | "stop" | "dead";
  compact?: boolean;
  /** 지금 가장 막힌 곳 */
  hot?: boolean;
  picked?: boolean;
  onPick?: () => void;
  children?: ReactNode;
}) {
  const pad = props.compact ? 8 : 14;
  return (
    <g
      className={`box ${props.tone}${props.hot ? " hot" : ""}${props.picked ? " picked" : ""}${props.onPick ? " pickable" : ""}`}
      onClick={props.onPick}
    >
      {props.hot && <rect x={props.x - 5} y={props.y - 5} width={props.w + 10} height={props.h + 10} rx={14} className="hot-ring" />}
      <rect x={props.x} y={props.y} width={props.w} height={props.h} rx={14} className="frame" />
      <text x={props.x + pad} y={props.y + 22} className={props.compact ? "title compact" : "title"}>{props.title}</text>
      {props.compact ? (
        <text x={props.x + pad} y={props.y + 39} className="state">{props.state}</text>
      ) : (
        <text x={props.x + props.w - pad} y={props.y + 22} textAnchor="end" className="state">{props.state}</text>
      )}
      {props.children}
    </g>
  );
}

/** 선의 굵기와 점의 수가 처리량이다. 끝점이 바뀌면 선이 새 자리로 움직인다. */
function Edge(props: {
  x1: number;
  y1: number;
  x2: number;
  y2: number;
  rate: number;
  unit: number;
  max: number;
  dashed?: boolean;
  moved?: boolean;
}) {
  const dots = props.rate > 0 ? Math.min(4, Math.max(1, Math.round(props.rate / props.unit))) : 0;
  const width = props.rate > 0 && props.max > 0 ? 1.5 + 3.5 * (props.rate / Math.max(props.max, 100)) : 1.5;
  const vars = {
    "--x1": `${props.x1}px`,
    "--y1": `${props.y1}px`,
    "--x2": `${props.x2}px`,
    "--y2": `${props.y2}px`,
  } as CSSProperties;
  const d = `M${props.x1},${props.y1} L${props.x2},${props.y2 - 3}`;
  return (
    <g>
      <path
        d={d}
        className={`edge${props.dashed ? " dashed" : ""}${props.rate > 0 ? " live" : ""}${props.moved ? " moved" : ""}`}
        style={{ d: `path("${d}")`, strokeWidth: width } as CSSProperties}
        markerEnd="url(#arrowhead)"
      />
      {Array.from({ length: dots }, (_, i) => (
        <circle key={i} r={3.5} className="dot" style={{ ...vars, animationDelay: `${(-i / dots).toFixed(3)}s` }} />
      ))}
    </g>
  );
}
