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

// ---------------------------------------------------------------- 접수와 큐
const intakeFrames: Caption[] = [
  { title: "평소에는 들어온 만큼 바로 나갑니다", text: "수집 서버는 이벤트를 큐에 넣고, 큐가 받았다고 확인하면 202로 답합니다. 집계는 워커가 뒤에서 합니다." },
  {
    title: "몰려도 접수는 바로 답하고, 큐가 차오릅니다",
    text: "접수는 큐에 넣는 데서 끝납니다. 워커가 읽는 속도보다 많이 온 만큼은 큐에 쌓입니다.",
    why: "접수 확인은 몰릴 때도 1초 안에 돌려줘야 하지만 집계는 15분쯤 늦어도 됩니다. 급한 일과 덜 급한 일을 큐로 나눴습니다.",
  },
  { title: "몰림이 지나가면 워커가 따라잡습니다", text: "쌓인 이벤트는 사라지지 않고, 워커가 읽어 가며 줄어듭니다." },
  {
    title: "큐가 1초 안에 답하지 않으면 받았다고 하지 않습니다",
    text: "수집 서버는 503으로 답합니다. 보낸 쪽이 같은 event_id로 다시 보내야 합니다.",
    why: "확인 전에 받았다고 답하면, 큐에 들어가지 못한 이벤트를 보낸 쪽은 받은 줄 알고 다시 보내지 않습니다. 게이트웨이가 다시 보내는 부분은 아직 만들지 않았습니다.",
  },
];

export function IntakePicture() {
  return <Player frames={intakeFrames}>{(index, moveMs) => <IntakeStage index={index} moveMs={moveMs} />}</Player>;
}

function IntakeStage({ index, moveMs }: { index: number; moveMs: number }) {
  const { fade } = useMove(moveMs);
  const incoming = [3, 9, 3, 9][index];
  const level = [0.1, 0.78, 0.32, 0.78][index];
  const down = index === 3;
  const TANK_Y = 178;
  const TANK_H = 140;
  const fillH = TANK_H * level;
  return (
    <svg viewBox={`0 0 ${W} 420`} role="img" aria-label={intakeFrames[index].title} className="picture">
      <SoftShadow />
      <text x={360} y={22} textAnchor="middle" className="p-note">들어오는 이벤트</text>
      {Array.from({ length: 9 }, (_, i) => (
        <circle key={i} cx={200 + i * 40} cy={48} r={11} className="p-drop" style={fade(i >= 3 ? i < incoming : true)} />
      ))}
      <path d="M360,64 v26" className="p-pipe" />

      <g className={down ? "p-step bad" : "p-step"}>
        <rect x={210} y={92} width={300} height={52} rx={14} filter="url(#m-shadow)" />
        <text x={228} y={124} className="p-box-title">수집 서버</text>
        <rect x={382} y={104} width={114} height={28} rx={14} className="p-reply" />
        <text x={439} y={123} textAnchor="middle" className="p-reply-text">{down ? "503 · 다시" : "202 · 접수"}</text>
      </g>
      <text x={524} y={123} className="p-note">1초 안에 답</text>

      <path d="M360,144 v34" className="p-pipe" />
      <g style={fade(down)}><Cross x={360} y={161} /></g>

      <g className={down ? "p-tank down" : "p-tank"}>
        <rect x={270} y={TANK_Y} width={180} height={TANK_H} rx={16} />
        <rect
          x={276}
          y={TANK_Y + TANK_H - 6 - fillH}
          width={168}
          height={fillH}
          rx={11}
          className="p-tank-fill"
          style={{ transition: `y ${moveMs}ms ${EASE}, height ${moveMs}ms ${EASE}` }}
        />
        <text x={360} y={TANK_Y + 28} textAnchor="middle" className="p-box-title">큐</text>
        <text x={360} y={TANK_Y + TANK_H - 16} textAnchor="middle" className="p-tank-text">
          {down ? "답 없음" : ["거의 비어 있음", "쌓이는 중", "줄어드는 중"][index]}
        </text>
      </g>
      <text x={464} y={TANK_Y + 76} className="p-note">15분쯤 늦어도 됨</text>

      <path d="M360,318 v38" className="p-pipe" />
      {[0, 1, 2].map((i) => (
        <circle key={i} cx={360} cy={326 + i * 11} r={4} className="p-drop" style={fade(!down, 0.2)} />
      ))}
      <g className="p-step">
        <rect x={210} y={356} width={300} height={48} rx={14} filter="url(#m-shadow)" />
        <text x={228} y={386} className="p-box-title">워커</text>
        <text x={496} y={386} textAnchor="end" className="p-gate-sub">늘 같은 속도로 읽는다</text>
      </g>
    </svg>
  );
}

// ---------------------------------------------------------------- 집계와 병목
const aggregationFrames: Caption[] = [
  { title: "한 고객의 이벤트가 두 구역에 퍼져 있습니다", text: "구역을 event_id로 나누기 때문입니다. 한 건이 입력 토큰 100개라고 합시다." },
  {
    title: "워커가 메모리에서 먼저 합칩니다",
    text: "이벤트마다 DB에 쓰지 않습니다. 같은 고객, 모델, 토큰 종류, 요청 시(時)끼리 더해 한 값으로 만듭니다.",
    why: "실제 묶음은 최대 2,000건입니다. 그것이 몇 행의 더하기로 줄어들어, DB 쓰기 횟수가 유입량을 따라가지 않습니다.",
  },
  { title: "행이 하나라면 두 워커가 줄을 섭니다", text: "같은 행을 고치려면 앞의 워커가 끝날 때까지 기다려야 합니다. 대형 고객일수록 심해집니다." },
  {
    title: "그래서 구역마다 자기 행에 더합니다",
    text: "워커 1은 구역 0의 행에, 워커 2는 구역 1의 행에 더합니다. 같은 고객이지만 서로 다른 행입니다.",
    why: "구역 하나는 워커 한 대만 맡으므로, 행을 구역으로 나누면 워커끼리 기다릴 일이 없습니다.",
  },
  { title: "읽을 때 합칩니다", text: "청구와 화면은 구역별 행을 SUM으로 합쳐 읽습니다. 덧셈은 순서와 상관없어서 나눠 더한 뒤 합쳐도 값이 같습니다." },
];

export function AggregationPicture() {
  return <Player frames={aggregationFrames}>{(index, moveMs) => <AggregationStage index={index} moveMs={moveMs} />}</Player>;
}

function AggregationStage({ index, moveMs }: { index: number; moveMs: number }) {
  const { move, fade } = useMove(moveMs);
  const LX = 220;
  const RX = 500;
  const dots = (cx: number, count: number) =>
    Array.from({ length: count }, (_, i) => {
      const at: [number, number] = index === 0 ? [cx - 44 + (i % 3) * 44, 62 + Math.floor(i / 3) * 34] : [cx, 132];
      return (
        <g key={`${cx}-${i}`} style={move(at[0], at[1], index === 0 ? 1 : 0)}>
          <circle r={12} className="p-drop" />
        </g>
      );
    });
  const single = index === 2;
  const left: [number, number] = index <= 1 ? [LX, 132] : single ? [500, 262] : [500, 242];
  const right: [number, number] = index <= 1 ? [RX, 132] : single ? [RX, 196] : [500, 298];
  const Row = (props: { y: number; label: string }) => (
    <g className="p-row">
      <rect x={150} y={props.y} width={420} height={44} rx={12} />
      <text x={170} y={props.y + 28}>{props.label}</text>
    </g>
  );
  return (
    <svg viewBox={`0 0 ${W} 420`} role="img" aria-label={aggregationFrames[index].title} className="picture">
      <SoftShadow />
      <text x={LX} y={26} textAnchor="middle" className="p-note">구역 0 · 워커 1</text>
      <text x={RX} y={26} textAnchor="middle" className="p-note">구역 1 · 워커 2</text>
      {dots(LX, 6)}
      {dots(RX, 4)}

      <text x={150} y={212} className="p-note" style={fade(index >= 2)}>DB</text>
      <g style={fade(single)}><Row y={240} label="고객 A" /></g>
      <g style={fade(!single && index >= 3, index <= 1 ? 0.35 : 0)}>
        <Row y={220} label="고객 A · 구역 0" />
        <Row y={276} label="고객 A · 구역 1" />
      </g>

      <g style={move(left[0], left[1], index === 0 ? 0 : 1)} className="p-sum-block">
        <rect x={-52} y={-17} width={104} height={34} rx={10} />
        <text textAnchor="middle" dy="5">+600</text>
      </g>
      <g style={move(right[0], right[1], index === 0 ? 0 : 1)} className={single ? "p-sum-block wait" : "p-sum-block"}>
        <rect x={-52} y={-17} width={104} height={34} rx={10} />
        <text textAnchor="middle" dy="5">+400</text>
      </g>
      <text x={566} y={201} className="p-note bad" style={fade(single)}>기다림</text>

      <g style={fade(index >= 4)} className="p-read">
        <path d="M588,224 q16,48 0,92" />
        <rect x={230} y={352} width={260} height={50} rx={25} />
        <text x={360} y={384} textAnchor="middle">합쳐 읽으면 1,000</text>
      </g>
    </svg>
  );
}

// ---------------------------------------------------------------- 월 마감과 이월
const closeFrames: Caption[] = [
  { title: "1월과 2월에 사용량이 쌓였습니다", text: "고객 A입니다. 1월의 금액은 반올림하지 않은 22.087, 2월은 0.8입니다." },
  {
    title: "마감 전에 확인합니다",
    text: "유예 2시간이 지났는지, 워커와 보관소가 다 읽었는지, 단가를 찾지 못한 사용량이 없는지 봅니다. 그다음 사용량 대사와 금액 재계산을 통과해야 합니다.",
    why: "하나라도 걸리면 아무것도 바꾸지 않고 이유를 돌려줍니다. 확인되지 않은 숫자로 청구서를 내지 않기 위해서입니다.",
  },
  {
    title: "1월을 닫고 청구서 22원을 만듭니다",
    text: "22.087을 마지막에 한 번만 반올림합니다. 여기서부터 1월의 집계와 청구서는 고치지 않습니다.",
    why: "줄마다 반올림하면 오차가 쌓이므로 반올림은 한 번입니다.",
  },
  { title: "마감 뒤에 1월 사용량이 늦게 도착합니다", text: "1월에 끝난 호출 L입니다. 워커는 저장할 때 1월이 마감된 것을 봅니다. 닫힌 달에는 들어가지 않습니다." },
  {
    title: "다음 열린 달로 넘깁니다",
    text: "L은 1월에 쓴 것으로 기록되지만 청구할 달은 2월입니다. 금액 2.2는 요청한 시각의 단가로 계산합니다.",
    why: "마감한 달의 숫자가 바뀌면 고객이 받은 청구서와 기록이 어긋납니다. 그렇다고 버리면 쓴 만큼 청구하지 못합니다.",
  },
  { title: "2월 청구서에 따로 보입니다", text: "2월분 0.8과 이월된 1월분 2.2를 합쳐 3.0, 3원입니다." },
];

export function ClosePicture() {
  return (
    <Player frames={closeFrames} note="느리게 다시 그린 그림입니다. 금액은 시연 고객 A의 실제 값입니다.">
      {(index, moveMs) => <CloseStage index={index} moveMs={moveMs} />}
    </Player>
  );
}

function CloseStage({ index, moveMs }: { index: number; moveMs: number }) {
  const { move, fade } = useMove(moveMs);
  const jan = index <= 0 ? "open" : index === 1 ? "check" : "closed";
  const feb = index >= 5 ? "closed" : "open";
  const late: { at: [number, number]; o: number } =
    index <= 2 ? { at: [640, 16], o: 0 } : index === 3 ? { at: [608, 100], o: 1 } : { at: [420, 320], o: 1 };
  const Month = (props: { y: number; name: string; state: string; label: string }) => (
    <g className={`p-month ${props.state}`}>
      <rect x={150} y={props.y} width={420} height={116} rx={18} filter="url(#m-shadow)" />
      <text x={172} y={props.y + 32} className="p-box-title">{props.name}</text>
      <text x={548} y={props.y + 32} textAnchor="end" className="p-box-state">{props.label}</text>
    </g>
  );
  return (
    <svg viewBox={`0 0 ${W} 420`} role="img" aria-label={closeFrames[index].title} className="picture">
      <SoftShadow />
      <Month y={36} name="1월" state={jan} label={jan === "open" ? "열림" : jan === "check" ? "확인 중" : "마감 · 고치지 않음"} />
      <text x={172} y={124} className={jan === "closed" ? "p-total dark" : "p-total"}>{jan === "closed" ? "청구서 22원" : "22.087"}</text>

      {["유예 지남", "다 읽음", "대사 맞음"].map((label, i) => (
        <g key={label} style={fade(index === 1)} className="p-check">
          <rect x={150 + i * 144} y={170} width={132} height={32} rx={16} />
          <text x={216 + i * 144} y={191} textAnchor="middle">✓ {label}</text>
        </g>
      ))}

      <Month y={244} name="2월" state={feb} label={feb === "open" ? "열림" : "마감"} />
      <text x={172} y={332} className={feb === "closed" ? "p-total dark" : "p-total"}>{feb === "closed" ? "청구서 3원" : "0.8"}</text>
      <text x={458} y={326} className="p-note" style={fade(index >= 4)}>1월 사용 · 2.2</text>

      <g style={fade(index === 3)}><Cross x={580} y={100} /></g>
      <path d="M608,124 C608,210 520,230 440,296" className="p-carry" style={fade(index >= 4)} />
      <g style={move(late.at[0], late.at[1], late.o)}><Ball label="L" tone={index === 3 ? "dup" : "blue"} /></g>
      <text x={636} y={105} className="p-note" style={fade(index === 3)}>늦게 옴</text>
    </svg>
  );
}

// ---------------------------------------------------------------- 토스 결제
const tossFrames: Caption[] = [
  { title: "64원과 94원을 합쳐 158원을 받습니다", text: "고객 B의 1월 64원은 최소 결제 금액 100원에 못 미쳐 받지 않고 두었습니다. 2월 94원과 합치면 158원입니다." },
  { title: "주문을 먼저 적습니다", text: "금액은 서버가 정합니다. 끝나지 않은 결제는 고객마다 하나만 있도록 DB가 막습니다." },
  {
    title: "돌아온 금액을 적어 둔 금액과 맞춰 봅니다",
    text: "카드 정보는 토스 결제창에만 들어가고 이 서버는 보지 않습니다. 결제창에서 돌아온 158원이 적어 둔 158원과 같은지 봅니다.",
    why: "금액이 브라우저를 거쳐 돌아오므로 그대로 믿을 수 없습니다. 다르면 승인하지 않습니다.",
  },
  { title: "토스에 승인을 요청합니다", text: "부르기 전에 승인 중이라고 먼저 적어 둡니다. 이때 실제로 결제가 확정됩니다." },
  {
    title: "그런데 답이 돌아오지 않았습니다",
    text: "토스는 결제를 끝냈는데 서버는 받은 것인지 못 받은 것인지 모릅니다.",
    why: "받지 못한 것으로 적으면 고객은 돈을 냈는데 청구서는 미납으로 남습니다.",
  },
  {
    title: "다시 승인하지 않고 조회해서 확인합니다",
    text: "토스에 그 결제를 조회하면 결제 완료, 158원, 같은 주문 번호입니다. 받은 것으로 적고 1월 청구서에 64원, 2월 청구서에 94원으로 나눠 적습니다.",
  },
];

export function TossPicture() {
  return (
    <Player frames={tossFrames} note="느리게 다시 그린 그림입니다. 금액은 시연 고객 B의 실제 값이고, 토스는 테스트 모드입니다.">
      {(index, moveMs) => <TossStage index={index} moveMs={moveMs} />}
    </Player>
  );
}

function TossStage({ index, moveMs }: { index: number; moveMs: number }) {
  const { move, fade } = useMove(moveMs);
  const state = ["합치는 중", "주문 적음", "금액 같음", "승인 중", "모름", "결제 완료"][index];
  const tone = index === 4 ? "unknown" : index === 5 || index === 2 ? "good" : "";
  const Pill = (props: { label: string; tone?: string }) => (
    <g className={`p-msg ${props.tone ?? ""}`}>
      <rect x={-74} y={-17} width={148} height={34} rx={17} />
      <text textAnchor="middle" dy="5">{props.label}</text>
    </g>
  );
  return (
    <svg viewBox={`0 0 ${W} 420`} role="img" aria-label={tossFrames[index].title} className="picture">
      <SoftShadow />
      <g className={`p-ledger ${tone}`}>
        <rect x={130} y={24} width={460} height={118} rx={18} filter="url(#m-shadow)" />
        <text x={152} y={54} className="p-box-title">서버의 기록</text>
        <text x={568} y={54} textAnchor="end" className="p-box-state">{state}</text>
      </g>
      <g className="p-inv">
        <rect x={152} y={76} width={96} height={44} rx={10} />
        <text x={200} y={104} textAnchor="middle">1월 64</text>
        <rect x={258} y={76} width={96} height={44} rx={10} />
        <text x={306} y={104} textAnchor="middle">2월 94</text>
      </g>
      <text x={372} y={106} className="p-note" style={fade(index >= 1, 0.4)}>주문</text>
      <text x={568} y={110} textAnchor="end" className="p-total dark">158원</text>

      <path d="M360,142 v156" className="p-rail" />

      <g style={move(index <= 1 ? 232 : 232, index <= 1 ? 272 : 184, index === 2 ? 1 : 0)}><Pill label="돌아온 금액 158" tone="good" /></g>
      <text x={330} y={190} className="p-eq" style={fade(index === 2)}>= 158</text>

      <g style={move(360, index <= 2 ? 170 : 262, index === 3 ? 1 : index === 4 ? 0.35 : 0)}><Pill label="승인 요청" /></g>
      <g style={move(500, index <= 3 ? 276 : 214, index === 4 ? 1 : 0)}><Pill label="답" tone="lost" /></g>
      <g style={fade(index === 4)}><Cross x={500} y={178} /></g>
      <g style={move(232, index <= 4 ? 170 : 222, index === 5 ? 1 : 0)}><Pill label="조회" /></g>
      <g style={move(488, index <= 4 ? 276 : 222, index === 5 ? 1 : 0)}><Pill label="결제 완료 · 158" tone="good" /></g>

      <g className={index >= 3 ? "p-ledger good" : "p-ledger"}>
        <rect x={130} y={300} width={460} height={92} rx={18} filter="url(#m-shadow)" />
        <text x={152} y={332} className="p-box-title">토스</text>
        <text x={568} y={332} textAnchor="end" className="p-box-state">{index >= 3 ? "결제 완료" : "기다림"}</text>
        <text x={152} y={368} className="p-gate-sub">카드 정보는 토스 결제창에만</text>
        <text x={568} y={370} textAnchor="end" className="p-strong" style={fade(index >= 3)}>158원</text>
      </g>
    </svg>
  );
}
