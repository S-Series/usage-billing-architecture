import type { CSSProperties } from "react";
import { Player, SoftShadow, type Caption } from "./Motion";

/**
 * 주제마다 핵심 하나를 그림만으로 읽히게 그린 도식. 위에서 아래로 흐른다.
 * 숫자는 설명을 위한 작은 예시이고, 번복의 94원과 8원은 시연 고객의 실제 값이다.
 */
const W = 720;
const EASE = "cubic-bezier(0.5, 0, 0.15, 1)";

function useMove(moveMs: number) {
  const move = (x: number, y: number, opacity = 1): CSSProperties => ({
    transform: `translate(${x}px, ${y}px)`,
    opacity,
    transition: `transform ${moveMs}ms ${EASE}, opacity ${Math.round(moveMs * 0.6)}ms`,
  });
  const fade = (on: boolean, dim = 0): CSSProperties => ({
    opacity: on ? 1 : dim,
    transition: `opacity ${Math.round(moveMs * 0.7)}ms`,
  });
  return { move, fade };
}

function Ball({ label, tone }: { label: string; tone: string }) {
  return (
    <g className={`p-ball ${tone}`}>
      <circle r={19} />
      <text textAnchor="middle" dy="5">{label}</text>
    </g>
  );
}

function Cross({ x, y }: { x: number; y: number }) {
  return <path d={`M${x - 7},${y - 7} l14,14 m0,-14 l-14,14`} className="p-cross" />;
}

// ---------------------------------------------------------------- 중복 방지
const dedupeFrames: Caption[] = [
  {
    title: "A, B, 그리고 A가 한 번 더 옵니다",
    text: "뒤의 A는 접수 확인을 못 받은 쪽이 같은 event_id로 다시 보낸 것입니다.",
  },
  { title: "처음 온 A는 두 문을 지나 합계에 더해집니다", text: "워커가 A를 기억하고, DB에도 A의 event_id가 적힙니다. 적는 것과 더하는 것은 한 트랜잭션입니다." },
  { title: "B도 지나갑니다", text: "합계는 2건입니다." },
  {
    title: "곧바로 다시 온 A는 첫 문에서 막힙니다",
    text: "워커는 방금 저장한 event_id를 1분 동안 기억합니다. DB까지 가지 않고 버립니다.",
    why: "재전송은 대부분 곧바로 옵니다. DB에 가기 전에 걸러 쓰기를 줄입니다. 기억은 사라져도 되는 값이라 틀려도 결과는 같습니다.",
  },
  { title: "1분이 지나 워커의 기억이 비었습니다", text: "그 뒤에 A가 또 옵니다." },
  {
    title: "기억이 비어도 둘째 문에서 막힙니다",
    text: "DB에 A의 event_id가 이미 있어 들어가지 않습니다. 합계는 2건 그대로입니다.",
    why: "워커의 기억이 비었든 틀렸든, 같은 event_id는 DB의 기본 키에서 한 번만 통과합니다. 이것이 최종 방어선입니다.",
  },
];

export function DedupePicture() {
  return (
    <Player frames={dedupeFrames}>
      {(index, moveMs) => <DedupeStage index={index} moveMs={moveMs} />}
    </Player>
  );
}

function DedupeStage({ index, moveMs }: { index: number; moveMs: number }) {
  const { move, fade } = useMove(moveMs);
  const G1 = 132; // 워커의 기억
  const G2 = 232; // DB의 명부
  const memory = index === 1 ? ["A"] : index === 2 || index === 3 ? ["A", "B"] : [];
  const ledger = index === 0 ? [] : index === 1 ? ["A"] : ["A", "B"];
  const total = index === 0 ? 0 : index === 1 ? 1 : 2;
  const block1 = index === 3;
  const block2 = index === 5;

  const a: [number, number] = index === 0 ? [300, 52] : [332, 366];
  const b: [number, number] = index <= 1 ? [360, 52] : [380, 366];
  const a2: [number, number] = index <= 2 ? [420, 52] : [360, G1 - 24];
  const a3: [number, number] = index <= 4 ? [360, 52] : [360, G2 - 24];

  const Gate = (props: { y: number; name: string; sub: string; ids: string[]; blocked: boolean; empty?: string }) => (
    <g className={props.blocked ? "p-gate blocked" : "p-gate"}>
      <rect x={150} y={props.y} width={420} height={46} rx={12} filter="url(#m-shadow)" />
      <text x={168} y={props.y + 21} className="p-gate-name">{props.name}</text>
      <text x={168} y={props.y + 37} className="p-gate-sub">{props.sub}</text>
      {props.ids.map((id, i) => (
        <g key={id} transform={`translate(${520 - i * 34}, ${props.y + 23})`} className="p-chip">
          <rect x={-14} y={-12} width={28} height={24} rx={7} />
          <text textAnchor="middle" dy="5">{id}</text>
        </g>
      ))}
      {props.ids.length === 0 && props.empty && <text x={552} y={props.y + 28} textAnchor="end" className="p-gate-sub">{props.empty}</text>}
    </g>
  );

  return (
    <svg viewBox={`0 0 ${W} 420`} role="img" aria-label={dedupeFrames[index].title} className="picture">
      <SoftShadow />
      <line x1={360} y1={80} x2={360} y2={330} className="p-rail" />
      <Gate y={G1} name="첫 문 · 워커의 기억" sub="1분 동안만" ids={memory} blocked={block1} empty={index >= 4 ? "비었음" : ""} />
      <Gate y={G2} name="둘째 문 · DB" sub="event_id는 한 번만" ids={ledger} blocked={block2} />

      <rect x={230} y={332} width={260} height={68} rx={18} className="p-bucket" />
      <text x={470} y={375} textAnchor="end" className="p-total">{total}건</text>
      <text x={250} y={372} className="p-gate-name">합계</text>

      <g style={move(a[0], a[1])}><Ball label="A" tone="blue" /></g>
      <g style={move(b[0], b[1])}><Ball label="B" tone="blue" /></g>
      <g style={move(a2[0], a2[1], index >= 4 ? 0.25 : 1)}><Ball label="A" tone={index >= 3 ? "stopped" : "dup"} /></g>
      <g style={move(a3[0], a3[1], index >= 4 ? 1 : 0)}><Ball label="A" tone={index >= 5 ? "stopped" : "dup"} /></g>

      <g style={fade(block1)}><Cross x={398} y={G1 - 24} /></g>
      <g style={fade(block2)}><Cross x={398} y={G2 - 24} /></g>
      <text x={440} y={57} className="p-note" style={fade(index <= 2)}>같은 event_id</text>
      <text x={398} y={57} className="p-note" style={fade(index === 4)}>1분 뒤에 또 온 A</text>
    </svg>
  );
}

// ---------------------------------------------------------------- 워커 장애와 인계
const failoverFrames: Caption[] = [
  { title: "큐에 여섯 건, 책갈피는 0입니다", text: "워커 1이 이 구역을 맡았습니다. 큐는 읽어 가도 이벤트를 지우지 않습니다." },
  { title: "워커 1이 0, 1, 2를 집어 듭니다", text: "아직 DB에는 아무것도 쓰지 않았습니다." },
  {
    title: "합계와 책갈피가 함께 움직입니다",
    text: "책갈피가 0일 때만 3으로 옮기고 합계를 더합니다. 둘은 한 트랜잭션이라 함께 반영되거나 함께 취소됩니다.",
    why: "합계는 저장됐는데 책갈피는 안 옮겨진 상태가 없어야 다시 읽어도 두 번 더해지지 않습니다. 그래서 책갈피를 큐가 아니라 합계와 같은 DB에 둡니다.",
  },
  { title: "워커 1이 3, 4, 5를 집어 듭니다", text: "다음 묶음입니다." },
  {
    title: "저장하기 전에 워커 1이 죽습니다",
    text: "들고 있던 3, 4, 5는 사라졌습니다. 책갈피는 여전히 3이고 합계도 3건입니다.",
    why: "책갈피가 함께 옮겨지지 않았으므로 잃은 것이 없습니다. 큐에는 3, 4, 5가 그대로 있습니다.",
  },
  { title: "워커 2가 책갈피부터 다시 읽습니다", text: "큐가 응답이 끊긴 것을 알아차리면(약 10초) 구역을 넘깁니다. 워커 2는 DB의 책갈피 3부터 읽습니다." },
  { title: "저장하면 합계 6, 책갈피 6입니다", text: "빠진 것도, 두 번 더해진 것도 없습니다." },
  {
    title: "늦게 깨어난 워커 1의 저장은 거절됩니다",
    text: "워커 1이 죽은 것이 아니라 멈춰 있었다면, 들고 있던 3, 4, 5를 저장하려 합니다. 자기가 아는 책갈피는 3인데 DB는 6이라 한 행도 바뀌지 않습니다.",
    why: "저장은 책갈피가 내가 읽기 시작한 위치와 같을 때만 됩니다. 이 조건이 없으면 3, 4, 5가 두 번 더해집니다.",
  },
];

export function FailoverPicture() {
  return (
    <Player frames={failoverFrames}>
      {(index, moveMs) => <FailoverStage index={index} moveMs={moveMs} />}
    </Player>
  );
}

function FailoverStage({ index, moveMs }: { index: number; moveMs: number }) {
  const { move, fade } = useMove(moveMs);
  const CELL = 64;
  const TAPE_X = 168;
  const cellX = (k: number) => TAPE_X + k * CELL + CELL / 2;
  const mark = index <= 1 ? 0 : index <= 5 ? 3 : 6;
  const total = mark;
  const w1 = index <= 3 ? "on" : index <= 6 ? "dead" : "late";
  const w2 = index >= 5 ? "on" : "idle";
  const W1X = 90;
  const W2X = 390;
  const inWorker = (wx: number, k: number): [number, number] => [wx + 70 + (k % 3) * 50, 208];
  const inDb = (k: number): [number, number] => [208 + k * 38, 382];

  const first = (k: number): { at: [number, number]; o: number } =>
    index === 0 ? { at: [cellX(k), 62], o: 0 } : index === 1 ? { at: inWorker(W1X, k), o: 1 } : { at: inDb(k), o: 1 };
  const lost = (k: number): { at: [number, number]; o: number } =>
    index <= 2
      ? { at: [cellX(k), 62], o: 0 }
      : index === 3
        ? { at: inWorker(W1X, k), o: 1 }
        : index <= 6
          ? { at: inWorker(W1X, k), o: index === 4 ? 0.9 : 0.25 }
          : { at: [262 + (k - 3) * 50, 282], o: 1 };
  const second = (k: number): { at: [number, number]; o: number } =>
    index <= 4 ? { at: [cellX(k), 62], o: 0 } : index === 5 ? { at: inWorker(W2X, k), o: 1 } : { at: inDb(k), o: 1 };

  const Worker = (props: { x: number; name: string; state: string; label: string }) => (
    <g className={`p-worker ${props.state}`}>
      <rect x={props.x} y={148} width={240} height={88} rx={16} filter="url(#m-shadow)" />
      <text x={props.x + 16} y={174} className="p-box-title">{props.name}</text>
      <text x={props.x + 224} y={174} textAnchor="end" className="p-box-state">{props.label}</text>
    </g>
  );

  return (
    <svg viewBox={`0 0 ${W} 430`} role="img" aria-label={failoverFrames[index].title} className="picture">
      <SoftShadow />
      <text x={TAPE_X} y={26} className="p-note">큐 · 읽어 가도 지워지지 않는다</text>
      {[0, 1, 2, 3, 4, 5].map((k) => (
        <g key={k} className={k < mark ? "p-cell done" : "p-cell"}>
          <rect x={TAPE_X + k * CELL + 3} y={38} width={CELL - 6} height={48} rx={10} />
          <text x={cellX(k)} y={68} textAnchor="middle">{k}</text>
        </g>
      ))}
      {/* 책갈피: 다음에 읽을 자리 */}
      <g style={move(TAPE_X + mark * CELL, 0)} className="p-mark">
        <path d="M0,88 L-9,104 L9,104 Z" />
        <rect x={-30} y={104} width={60} height={24} rx={12} />
        <text textAnchor="middle" y={121}>책갈피</text>
      </g>

      <Worker x={W1X} name="워커 1" state={w1} label={w1 === "on" ? "구역 담당" : w1 === "dead" ? "죽음" : "늦게 깨어남"} />
      <Worker x={W2X} name="워커 2" state={w2} label={w2 === "on" ? "넘겨받음" : "대기"} />
      <g style={fade(w1 === "dead")}><Cross x={300} y={212} /></g>

      {/* DB: 합계와 책갈피가 한 상자에 */}
      <g className={index === 7 ? "p-db refuse" : index === 2 || index === 6 ? "p-db commit" : "p-db"}>
        <rect x={170} y={300} width={380} height={112} rx={18} filter="url(#m-shadow)" />
        <text x={190} y={326} className="p-box-title">DB · 한 번에 저장</text>
        <text x={190} y={352} className="p-gate-sub">합계 <tspan className="p-strong">{total}건</tspan></text>
        <text x={456} y={352} className="p-gate-sub">책갈피</text>
        <text x={456} y={394} className="p-total">{mark}</text>
        <path d="M438,340 v60" className="p-tie" />
      </g>

      {[0, 1, 2].map((k) => {
        const s = first(k);
        return <g key={`a${k}`} style={move(s.at[0], s.at[1], s.o)}><Ball label={String(k)} tone="blue small" /></g>;
      })}
      {[3, 4, 5].map((k) => {
        const s = second(k);
        return <g key={`c${k}`} style={move(s.at[0], s.at[1], s.o)}><Ball label={String(k)} tone="blue small" /></g>;
      })}
      {[3, 4, 5].map((k) => {
        const s = lost(k);
        return (
          <g key={`b${k}`} style={move(s.at[0], s.at[1], s.o)}>
            <Ball label={String(k)} tone={index >= 7 ? "dup small" : index >= 4 ? "stopped small" : "blue small"} />
          </g>
        );
      })}
      <g style={fade(index === 7)}>
        <Cross x={420} y={282} />
        <text x={440} y={287} className="p-note bad">책갈피가 3이 아님</text>
      </g>
    </svg>
  );
}

// ---------------------------------------------------------------- 번복과 환불
const reversalFrames: Caption[] = [
  { title: "청구서 94원을 이미 받았습니다", text: "고객 B의 2월 청구서입니다. 반올림 전 금액은 94.2입니다." },
  { title: "그런데 같은 호출이 두 번 청구됐습니다", text: "event_id가 달라 중복 방지로는 걸러지지 않았습니다. 그 호출의 금액은 8.1입니다." },
  {
    title: "청구서는 고치지 않고 차감 기록을 붙입니다",
    text: "94.2에서 8.1을 뺀 86.1을 다시 한 번만 반올림한 86원이 맞는 청구액입니다. 차감 기록과 환불할 것은 한 트랜잭션으로 적습니다.",
    why: "DB의 숫자를 직접 고치면 누가 언제 왜 고쳤는지 남지 않습니다. 마감한 달은 바뀌지 않는다는 원칙도 깨집니다.",
  },
  {
    title: "더 받은 8원을 바로 돌려줍니다",
    text: "받은 94원과 맞는 청구액 86원의 차이입니다. 다음 달 청구에서 빼 주지 않습니다.",
    why: "다음 달까지 고객의 돈을 쥐고 있으면 고객이 손해 보지 않는다는 원칙이 깨집니다. 고객이 다음 달에 쓰지 않으면 돌려줄 길도 없습니다.",
  },
  {
    title: "답을 못 받아 다시 물어도 한 번만 환불됩니다",
    text: "환불마다 고정된 키를 함께 보냅니다. 같은 키로 다시 부르면 결제 회사는 한 번만 환불하고 처음의 결과를 돌려줍니다.",
  },
];

export function ReversalPicture() {
  return (
    <Player
      frames={reversalFrames}
      note="느리게 다시 그린 그림입니다. 94원, 8.1, 8원은 시연 고객 B의 실제 값입니다."
    >
      {(index, moveMs) => <ReversalStage index={index} moveMs={moveMs} />}
    </Player>
  );
}

function ReversalStage({ index, moveMs }: { index: number; moveMs: number }) {
  const { move, fade } = useMove(moveMs);
  const UNIT = 4.3;
  const BAR_X = 206;
  const paidW = 94 * UNIT;
  const rightW = 86 * UNIT;
  const adjusted = index >= 2;
  const refunded = index >= 3;

  return (
    <svg viewBox={`0 0 ${W} 430`} role="img" aria-label={reversalFrames[index].title} className="picture">
      <SoftShadow />
      {/* 청구서 */}
      <g className="p-invoice">
        <rect x={84} y={18} width={250} height={176} rx={16} filter="url(#m-shadow)" />
        <text x={104} y={46} className="p-box-title">2월 청구서</text>
        <text x={314} y={46} textAnchor="end" className="p-lock" style={fade(adjusted)}>그대로 둠</text>
        {["호출 3", "호출 4", "호출 4"].map((label, i) => (
          <g key={i} className={i === 2 && index >= 1 ? "p-item twice" : "p-item"}>
            <rect x={100} y={60 + i * 30} width={218} height={24} rx={7} />
            <text x={112} y={77 + i * 30}>{label}</text>
            {i === 2 && <text x={306} y={77 + i * 30} textAnchor="end" style={fade(index >= 1)}>두 번 · 8.1</text>}
          </g>
        ))}
        <text x={314} y={178} textAnchor="end" className="p-total dark">94원</text>
        <text x={104} y={176} className="p-gate-sub">받은 돈</text>
      </g>

      {/* 차감 기록: 옆에서 들어와 붙는다 */}
      <g style={move(adjusted ? 0 : 140, 0, adjusted ? 1 : 0)} className="p-slip">
        <path d="M334,106 h44" className="p-clip" />
        <rect x={378} y={62} width={250} height={90} rx={16} filter="url(#m-shadow)" />
        <text x={398} y={90} className="p-box-title">차감 기록</text>
        <text x={398} y={128} className="p-total bad">-8.1</text>
        <text x={608} y={126} textAnchor="end" className="p-gate-sub">같은 호출이 두 번</text>
      </g>

      {/* 받은 돈과 맞는 청구액 */}
      <text x={84} y={248} className="p-row-label">받은 돈</text>
      <rect x={BAR_X} y={228} width={rightW} height={30} rx={8} className="p-bar paid" />
      <text x={BAR_X + 12} y={248} className="p-bar-text">{refunded ? "86원" : "94원"}</text>
      <g style={fade(adjusted)}>
        <text x={84} y={300} className="p-row-label">맞는 청구액</text>
        <rect x={BAR_X} y={280} width={rightW} height={30} rx={8} className="p-bar right" />
        <text x={BAR_X + 12} y={300} className="p-bar-text">86원</text>
        <line x1={BAR_X + rightW} y1={220} x2={BAR_X + rightW} y2={318} className="p-level" />
      </g>

      {/* 더 받은 8원: 떨어져 나와 고객에게 간다 */}
      <g style={move(refunded ? 360 - (BAR_X + rightW + 17) : 0, refunded ? 144 : 0)} className={adjusted ? "p-over hot" : "p-over"}>
        <rect x={BAR_X + rightW} y={228} width={paidW - rightW} height={30} rx={8} />
        <text x={BAR_X + rightW + 17} y={248} textAnchor="middle" style={fade(adjusted)}>8</text>
      </g>

      <g className={refunded ? "p-customer got" : "p-customer"}>
        <rect x={250} y={356} width={220} height={60} rx={30} />
        <text x={280} y={392} className="p-box-title">고객</text>
        <text x={450} y={392} textAnchor="end" className="p-box-state" style={fade(refunded)}>8원 환불</text>
      </g>
      <g style={fade(index >= 4)} className="p-key">
        <rect x={486} y={368} width={150} height={36} rx={18} />
        <text x={561} y={391} textAnchor="middle">같은 키 · 한 번만</text>
      </g>
    </svg>
  );
}
