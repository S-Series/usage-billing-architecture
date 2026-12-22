import type { CSSProperties, ReactNode } from "react";
import type { Overview } from "./api";

export type Rates = {
  /** 구역별로 큐에 들어가는 속도 (건/초). 순서는 구역 번호 순 */
  into: number[];
  /** 구역별로 워커가 읽어 가는 속도 (건/초) */
  outOf: number[];
};

const W = 820;
const n = (v: number) => Math.round(v).toLocaleString("ko-KR");
const short = (v: number) => (v >= 10000 ? `${(v / 10000).toFixed(v >= 100000 ? 0 : 1)}만` : n(v));

/** 점 하나가 나타내는 건수. 가장 빠른 화살표의 점이 8개를 넘지 않게 고른다. */
function dotUnit(maxRate: number): number {
  for (const unit of [1, 10, 100, 1000, 10000]) {
    if (maxRate / unit <= 8) return unit;
  }
  return 100000;
}

export default function Diagram({ data, rates }: { data: Overview; rates: Rates }) {
  const parts = data.queue.partitions;
  const workers = data.worker.workers;
  const anyRunning = data.worker.present && data.worker.running;
  const sum = (xs: number[]) => xs.reduce((a, b) => a + b, 0);
  const totalIn = sum(rates.into);
  const totalOut = sum(rates.outOf);

  // 구역 상자
  const gap = 8;
  const partW = (W - 20 - gap * (parts.length - 1)) / Math.max(1, parts.length);
  const partX = (i: number) => 10 + i * (partW + gap);
  // 워커 상자
  const wCount = Math.max(1, workers.length);
  const workerW = Math.min(260, (W - 20 - 12 * (wCount - 1)) / wCount);
  const rowW = wCount * workerW + (wCount - 1) * 12;
  const workerX = (i: number) => (W - rowW) / 2 + i * (workerW + 12);
  const owner = new Map<number, number>();
  workers.forEach((w, wi) => w.partitions.forEach((p) => owner.set(p, wi)));
  const workerRate = workers.map((w) => sum(w.partitions.map((p) => rates.outOf[parts.findIndex((q) => q.partition === p)] ?? 0)));

  const unit = dotUnit(Math.max(0, ...rates.into, ...workerRate));
  const flowing = totalIn > 0 || totalOut > 0;
  const closedCount = data.periods.filter((p) => p.status === "CLOSED").length;
  // 어긋난 날짜가 있으면 그것을, 없으면 가장 최근 날짜를 보여 준다.
  const recon = data.reconciliations.find((r) => r.status === "MISMATCHED") ?? data.reconciliations[0];

  return (
    <div className="diagram">
      <svg viewBox={`0 0 ${W} 800`} role="img" aria-label="시스템 구조와 현재 상태">
        <defs>
          <marker id="arrowhead" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="7" markerHeight="7" orient="auto">
            <path d="M0,0 L10,5 L0,10 z" className="arrowhead" />
          </marker>
        </defs>

        {/* 수집 서버 → 구역 → 워커 → DB */}
        {parts.map((p, i) => {
          const x = partX(i) + partW / 2;
          const wi = owner.get(p.partition);
          return (
            <g key={p.partition}>
              <Edge x1={410} y1={92} x2={x} y2={140} rate={rates.into[i] ?? 0} unit={unit} />
              {wi !== undefined && (
                <Edge x1={x} y1={236} x2={workerX(wi) + workerW / 2} y2={300} rate={rates.outOf[i] ?? 0} unit={unit} />
              )}
            </g>
          );
        })}
        {workers.map((w, wi) =>
          w.running ? (
            <Edge key={w.name} x1={workerX(wi) + workerW / 2} y1={384} x2={300 + ((wi + 0.5) * 220) / wCount} y2={440} rate={workerRate[wi]} unit={unit} />
          ) : null,
        )}
        <Edge x1={410} y1={562} x2={410} y2={630} rate={0} unit={unit} dashed />
        <text x={420} y={600} className="edge-label">청구서를 만들 때 읽음</text>
        {!anyRunning && (
          <text x={410} y={274} textAnchor="middle" className="edge-label warn">
            워커가 멈춰 있어 큐에서 기다리는 중입니다. 잃어버린 것이 아닙니다.
          </text>
        )}

        <Box x={260} y={12} w={300} h={80} title="수집 서버" state={totalIn > 0 ? "접수 중" : "정상"} tone="ok">
          <text x={410} y={66} textAnchor="middle" className="big">{n(data.queue.accepted)}</text>
          <text x={410} y={82} textAnchor="middle" className="small">
            큐에 접수된 건수{totalIn > 0 ? ` · 초당 ${n(totalIn)}건` : ""}
          </text>
        </Box>

        {parts.map((p, i) => {
          const waiting = p.endOffset - p.bookmark;
          const held = owner.has(p.partition);
          const state = waiting === 0 ? "정상" : held ? "밀림" : "대기";
          const tone = waiting === 0 ? "ok" : held ? "busy" : "stop";
          const x = partX(i);
          const pct = p.endOffset === 0 ? 1 : p.bookmark / p.endOffset;
          return (
            <Box key={p.partition} x={x} y={140} w={partW} h={96} title={`구역 ${p.partition}`} state={state} tone={tone} compact>
              <text x={x + partW / 2} y={200} textAnchor="middle" className={waiting > 0 ? "mid warn" : "mid"}>
                {short(waiting)}
              </text>
              <text x={x + partW / 2} y={215} textAnchor="middle" className="tiny">기다림</text>
              <rect x={x + 8} y={222} width={partW - 16} height={6} rx={3} className="bar-bg" />
              <rect x={x + 8} y={222} width={(partW - 16) * pct} height={6} rx={3} className="bar-fg" />
            </Box>
          );
        })}

        {workers.length === 0 && (
          <Box x={210} y={300} w={400} h={72} title="워커" state="이 서버에서는 꺼짐" tone="stop" />
        )}
        {workers.map((w, wi) => {
          const x = workerX(wi);
          const state = w.killed ? "죽음" : !w.running ? "멈춤" : workerRate[wi] > 0 ? "처리 중" : "정상";
          return (
            <Box key={w.name} x={x} y={300} w={workerW} h={84} title={`워커 ${wi + 1}`} state={state} tone={w.running ? "ok" : "stop"} compact>
              <text x={x + 8} y={358} className="small">
                맡은 구역 {w.partitions.length > 0 ? w.partitions.join(", ") : "없음"}
              </text>
              <text x={x + 8} y={374} className="small">
                {workerRate[wi] > 0 ? `초당 ${n(workerRate[wi])}건` : w.running ? "기다리는 건 없음" : "꺼져 있음"}
              </text>
            </Box>
          );
        })}
        <Box x={130} y={440} w={560} h={122} title="PostgreSQL · 한 트랜잭션으로 함께 저장" state="정상" tone="ok">
          {[
            { label: "책갈피 (구역마다)", value: `${n(data.queue.consumed)}번째까지` },
            { label: "event_id 기록 (중복 방어)", value: `${n(data.worker.distinctEvents)}건` },
            { label: "사용량 합계", value: `${n(data.usage.billableTokens)} 토큰` },
          ].map((c, i) => (
            <g key={c.label}>
              <rect x={146 + i * 180} y={490} width={168} height={58} rx={8} className="inner" />
              <text x={230 + i * 180} y={514} textAnchor="middle" className="small">{c.label}</text>
              <text x={230 + i * 180} y={536} textAnchor="middle" className="mid">{c.value}</text>
            </g>
          ))}
        </Box>

        <Box x={260} y={630} w={300} h={70} title="청구서" state={data.invoices.length > 0 ? `${data.invoices.length}장 발행` : "아직 없음"} tone="ok">
          <text x={410} y={686} textAnchor="middle" className="small">요청 시각의 단가를 붙이고 마지막에 한 번 반올림</text>
        </Box>

        <Box
          x={20}
          y={722}
          w={240}
          h={66}
          title="원본 보관과 대사"
          state={!data.archive.running ? "멈춤" : data.archive.behind > 0 ? "밀림" : "정상"}
          tone={!data.archive.running ? "stop" : data.archive.behind > 0 ? "busy" : "ok"}
        >
          <text x={34} y={762} className="small">
            보관 {n(data.archive.archived)}건 · {(data.archive.sizeBytes / 1048576).toFixed(1)} MB
          </text>
          <text x={34} y={778} className="small">
            {recon === undefined
              ? "대사: 아직 하지 않음"
              : recon.status === "MATCHED"
                ? `대사: 일치 (${recon.ingestedDate})`
                : `대사: 불일치 ${n(recon.diffCount)}곳 (${recon.ingestedDate})`}
          </text>
        </Box>
        <Box x={290} y={722} w={240} h={66} title="월 마감과 이월" state={`${closedCount}개 달 마감`} tone="ok">
          <text x={304} y={762} className="small">열린 달 {data.periods.length - closedCount}개</text>
          <text x={304} y={778} className="small">대사가 맞아야 마감되고 청구서가 나옴</text>
        </Box>
        {["깨진 이벤트 격리 · 번복과 환불"].map((label) => (
          <g key={label} className="pending-box">
            <rect x={560} y={732} width={240} height={50} rx={10} />
            <text x={680} y={753} textAnchor="middle" className="small">{label}</text>
            <text x={680} y={772} textAnchor="middle" className="small">준비 중</text>
          </g>
        ))}
      </svg>
      <p className="legend">
        읽고 지나간 {n(data.queue.consumed)}건 = 반영 {n(data.worker.distinctEvents)}건 + 중복으로 걸러짐 {n(data.worker.duplicatesDropped)}건
      </p>
      <p className="muted legend">
        구역 상태: 정상(기다리는 건 없음), 밀림(워커가 따라잡는 중), 대기(맡은 워커가 없어 기다리는 중).
        워커를 죽이면 큐가 응답이 끊긴 것을 알아차린 뒤(약 10초) 남은 워커가 그 구역을 이어받습니다.{" "}
        {flowing
          ? `움직이는 점 하나 = 초당 ${n(unit)}건이고, 점의 수는 지금 처리량에 비례합니다.`
          : "데이터가 흐를 때만 화살표 위로 점이 움직입니다."}
      </p>
    </div>
  );
}

function Box(props: {
  x: number;
  y: number;
  w: number;
  h: number;
  title: string;
  state: string;
  tone: "ok" | "busy" | "stop";
  compact?: boolean;
  children?: ReactNode;
}) {
  const pad = props.compact ? 8 : 14;
  return (
    <g className={`box ${props.tone}`}>
      <rect x={props.x} y={props.y} width={props.w} height={props.h} rx={10} className="frame" />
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

function Edge(props: { x1: number; y1: number; x2: number; y2: number; rate: number; unit: number; dashed?: boolean }) {
  const dots = props.rate > 0 ? Math.min(8, Math.max(1, Math.round(props.rate / props.unit))) : 0;
  const style = {
    "--x1": `${props.x1}px`,
    "--y1": `${props.y1}px`,
    "--x2": `${props.x2}px`,
    "--y2": `${props.y2}px`,
  } as CSSProperties;
  return (
    <g>
      <line x1={props.x1} y1={props.y1} x2={props.x2} y2={props.y2 - 3} className={props.dashed ? "edge dashed" : "edge"} markerEnd="url(#arrowhead)" />
      {Array.from({ length: dots }, (_, i) => (
        <circle key={i} r={3.5} className="dot" style={{ ...style, animationDelay: `${(-i / dots).toFixed(3)}s` }} />
      ))}
    </g>
  );
}

