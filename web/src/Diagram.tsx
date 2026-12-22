import type { CSSProperties } from "react";
import type { Overview } from "./api";

export type Rates = {
  /** 구역별로 큐에 들어가는 속도 (건/초) */
  into: number[];
  /** 구역별로 워커가 읽어 가는 속도 (건/초) */
  outOf: number[];
};

const W = 820;
const PART_W = 240;
const PART_X = [20, 290, 560];
const n = (v: number) => Math.round(v).toLocaleString("ko-KR");

/** 점 하나가 나타내는 건수. 가장 빠른 화살표의 점이 8개를 넘지 않게 고른다. */
function dotUnit(maxRate: number): number {
  for (const unit of [1, 10, 100, 1000, 10000]) {
    if (maxRate / unit <= 8) return unit;
  }
  return 100000;
}

export default function Diagram({ data, rates }: { data: Overview; rates: Rates }) {
  const parts = data.queue.partitions;
  const running = data.worker.present && data.worker.running;
  const totalOut = rates.outOf.reduce((a, b) => a + b, 0);
  const totalIn = rates.into.reduce((a, b) => a + b, 0);
  const unit = dotUnit(Math.max(totalOut, ...rates.into, ...rates.outOf, 0));
  const flowing = totalIn > 0 || totalOut > 0;

  return (
    <div className="diagram">
      <svg viewBox={`0 0 ${W} 850`} role="img" aria-label="시스템 구조와 현재 상태">
        {/* 화살표 */}
        {parts.map((p, i) => {
          const x = PART_X[i] + PART_W / 2;
          return (
            <g key={p.partition}>
              <Edge x1={410} y1={92} x2={x} y2={150} rate={rates.into[i] ?? 0} unit={unit} />
              <Edge
                x1={x}
                y1={262}
                x2={310 + i * 100}
                y2={330}
                rate={rates.outOf[i] ?? 0}
                unit={unit}
                paused={!running}
              />
            </g>
          );
        })}
        <Edge x1={410} y1={422} x2={410} y2={490} rate={totalOut} unit={unit} paused={!running} />
        <Edge x1={410} y1={612} x2={410} y2={680} rate={0} unit={unit} dashed />
        <text x={420} y={650} className="edge-label">청구서를 만들 때 읽음</text>
        {!running && (
          <text x={410} y={300} textAnchor="middle" className="edge-label warn">
            워커가 멈춰 있어 큐에서 기다리는 중 (잃어버린 것이 아님)
          </text>
        )}

        {/* 수집 서버 */}
        <Box x={260} y={12} w={300} h={80} title="수집 서버" state={totalIn > 0 ? "접수 중" : "정상"} tone="ok">
          <text x={410} y={66} textAnchor="middle" className="big">{n(data.queue.accepted)}</text>
          <text x={410} y={82} textAnchor="middle" className="small">큐에 접수된 건수{totalIn > 0 ? ` · 초당 ${n(totalIn)}건` : ""}</text>
        </Box>

        {/* 큐 구역 */}
        {parts.map((p, i) => {
          const waiting = p.endOffset - p.bookmark;
          const state = waiting === 0 ? "정상" : running ? "밀림 (따라잡는 중)" : "기다리는 중";
          const tone = waiting === 0 ? "ok" : running ? "busy" : "stop";
          const x = PART_X[i];
          const pct = p.endOffset === 0 ? 1 : p.bookmark / p.endOffset;
          return (
            <Box key={p.partition} x={x} y={150} w={PART_W} h={112} title={`큐 구역 ${p.partition}`} state={state} tone={tone}>
              <text x={x + 14} y={212} className={waiting > 0 ? "big warn" : "big"}>{n(waiting)}</text>
              <text x={x + 14} y={228} className="small">기다리는 건수</text>
              <text x={x + PART_W - 14} y={206} textAnchor="end" className="small">끝 {n(p.endOffset)}</text>
              <text x={x + PART_W - 14} y={224} textAnchor="end" className="small">책갈피 {n(p.bookmark)}</text>
              <rect x={x + 14} y={240} width={PART_W - 28} height={8} rx={4} className="bar-bg" />
              <rect x={x + 14} y={240} width={(PART_W - 28) * pct} height={8} rx={4} className="bar-fg" />
            </Box>
          );
        })}

        {/* 워커 */}
        <Box
          x={210}
          y={330}
          w={400}
          h={92}
          title="워커"
          state={!data.worker.present ? "이 서버에서는 꺼짐" : running ? (totalOut > 0 ? "처리 중" : "정상") : "멈춤"}
          tone={running ? "ok" : "stop"}
        >
          <text x={224} y={388} className="small">
            맡은 구역: {data.worker.partitions.length > 0 ? data.worker.partitions.join(", ") : "없음"}
          </text>
          <text x={224} y={408} className="small">
            읽고 지나간 {n(data.queue.consumed)}건{totalOut > 0 ? ` · 초당 ${n(totalOut)}건` : ""}
          </text>
          <text x={596} y={388} textAnchor="end" className="small">반영 {n(data.worker.distinctEvents)}건</text>
          <text x={596} y={408} textAnchor="end" className="small">중복으로 걸러짐 {n(data.worker.duplicatesDropped)}건</text>
        </Box>

        {/* DB */}
        <Box x={130} y={490} w={560} h={122} title="PostgreSQL · 한 트랜잭션으로 함께 저장" state="정상" tone="ok">
          {[
            { label: "책갈피", value: `${n(data.queue.consumed)}번째까지` },
            { label: "event_id 기록 (중복 방어)", value: `${n(data.worker.distinctEvents)}건` },
            { label: "사용량 합계", value: `${n(data.usage.billableTokens)} 토큰` },
          ].map((c, i) => (
            <g key={c.label}>
              <rect x={146 + i * 180} y={540} width={168} height={58} rx={8} className="inner" />
              <text x={230 + i * 180} y={564} textAnchor="middle" className="small">{c.label}</text>
              <text x={230 + i * 180} y={586} textAnchor="middle" className="mid">{c.value}</text>
            </g>
          ))}
        </Box>

        {/* 청구서 */}
        <Box x={260} y={680} w={300} h={70} title="청구서" state={data.invoices.length > 0 ? `${data.invoices.length}장 발행` : "아직 없음"} tone="ok">
          <text x={410} y={736} textAnchor="middle" className="small">요청 시각의 단가를 붙이고 마지막에 한 번 반올림</text>
        </Box>

        {/* 아직 없는 단계 */}
        {["원본 보관과 대사", "깨진 이벤트 격리", "월 마감 · 이월 · 번복"].map((label, i) => (
          <g key={label} className="pending-box">
            <rect x={20 + i * 270} y={782} width={240} height={50} rx={10} />
            <text x={140 + i * 270} y={803} textAnchor="middle" className="small">{label}</text>
            <text x={140 + i * 270} y={822} textAnchor="middle" className="small">준비 중</text>
          </g>
        ))}
      </svg>
      <p className="muted legend">
        {flowing
          ? `움직이는 점 하나 = 초당 ${n(unit)}건. 점의 수는 지금 처리량에 비례합니다.`
          : "지금은 흐르는 데이터가 없습니다. 데이터가 흐를 때만 화살표 위로 점이 움직입니다."}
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
  children?: React.ReactNode;
}) {
  return (
    <g className={`box ${props.tone}`}>
      <rect x={props.x} y={props.y} width={props.w} height={props.h} rx={12} className="frame" />
      <text x={props.x + 14} y={props.y + 24} className="title">{props.title}</text>
      <text x={props.x + props.w - 14} y={props.y + 24} textAnchor="end" className="state">{props.state}</text>
      {props.children}
    </g>
  );
}

function Edge(props: {
  x1: number;
  y1: number;
  x2: number;
  y2: number;
  rate: number;
  unit: number;
  paused?: boolean;
  dashed?: boolean;
}) {
  const dots = props.rate > 0 ? Math.min(8, Math.max(1, Math.round(props.rate / props.unit))) : 0;
  const style = {
    "--x1": `${props.x1}px`,
    "--y1": `${props.y1}px`,
    "--x2": `${props.x2}px`,
    "--y2": `${props.y2}px`,
  } as CSSProperties;
  return (
    <g>
      <line
        x1={props.x1}
        y1={props.y1}
        x2={props.x2}
        y2={props.y2 - 4}
        className={props.paused || props.dashed ? "edge dashed" : "edge"}
        markerEnd="url(#arrowhead)"
      />
      {Array.from({ length: dots }, (_, i) => (
        <circle key={i} r={4} className="dot" style={{ ...style, animationDelay: `${(-i / dots).toFixed(3)}s` }} />
      ))}
      <defs>
        <marker id="arrowhead" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="7" markerHeight="7" orient="auto">
          <path d="M0,0 L10,5 L0,10 z" className="arrowhead" />
        </marker>
      </defs>
    </g>
  );
}
