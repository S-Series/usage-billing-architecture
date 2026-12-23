import type { CSSProperties } from "react";
import { Player, SoftShadow, type Caption } from "./Motion";

/**
 * 원본 대사를 그림으로. 같은 이벤트를 두 길이 따로 쌓고, 높이가 같은지 견준다.
 * 왼쪽은 워커가 더한 집계, 오른쪽은 고치지 않고 보관한 원본이다. 한 칸이 이벤트 한 건(토큰 100개)이다.
 */
const frames: Caption[] = [
  {
    title: "큐에 이벤트 세 건이 있습니다",
    text: "한 건이 토큰 100개라고 합시다. 큐는 읽어 가도 이벤트를 지우지 않습니다.",
  },
  {
    title: "같은 이벤트를 두 길이 따로 읽습니다",
    text: "워커와 보관 프로그램은 코드도, 읽는 위치를 적는 곳도 다릅니다.",
    why: "같은 코드로 만든 두 값은 같은 곳에서 같이 틀립니다. 정답지는 다른 길로 만들어야 비교가 뜻이 있습니다.",
  },
  {
    title: "한쪽은 더하고, 한쪽은 그대로 쌓습니다",
    text: "워커는 합쳐서 집계에 더합니다. 보관 프로그램은 이벤트를 고치지 않고 도착 날짜별 파일로 쌓습니다.",
  },
  {
    title: "높이가 같으면 맞습니다",
    text: "두 길이 큐의 끝까지 읽었을 때만 비교합니다. 원본을 event_id로 한 번씩만 세어 더하면 300, 집계도 300입니다. 맞아야 그 달을 마감할 수 있습니다.",
  },
  {
    title: "하나라도 어긋나면 그 자리가 드러납니다",
    text: "집계가 토큰 1개만큼 많아 원본 300, 집계 301입니다. 어느 고객의 어느 모델에서 얼마나 다른지 남기고, 그 달은 마감되지 않습니다.",
    why: "집계만 봐서는 301이 틀린 값인지 알 수 없습니다. 틀린 숫자로 청구서가 나가기 전에 멈추는 것이 대사의 역할입니다.",
  },
  {
    title: "바로잡으면 다시 맞고, 마감할 수 있습니다",
    text: "집계가 300으로 돌아오면 대사가 다시 맞습니다.",
  },
];

const W = 720;
const H = 430;
const BASE = 352; // 탑이 서는 바닥
const UNIT = 54; // 이벤트 한 건의 높이
const BLOCK_W = 132;
const LEFT = 214; // 집계 탑의 가운데
const RIGHT = 506; // 원본 탑의 가운데
const LABELS = ["A", "B", "C"];

export default function ReconcileMotion() {
  return (
    <Player
      frames={frames}
      note="느리게 다시 그린 그림입니다. 실제 대사는 도착 날짜 하루치의 원본 전체를 다시 더해 집계와 비교합니다."
    >
      {(index, moveMs) => <Stage index={index} moveMs={moveMs} />}
    </Player>
  );
}

function Stage({ index, moveMs }: { index: number; moveMs: number }) {
  const ease = "cubic-bezier(0.5, 0, 0.15, 1)";
  const move = (x: number, y: number, more: CSSProperties = {}): CSSProperties => ({
    transform: `translate(${x}px, ${y}px)`,
    transition: `transform ${moveMs}ms ${ease}, opacity ${Math.round(moveMs * 0.6)}ms`,
    ...more,
  });
  const fade = (on: boolean): CSSProperties => ({ opacity: on ? 1 : 0, transition: `opacity ${Math.round(moveMs * 0.7)}ms` });

  const stacked = index >= 2;
  const compared = index >= 3;
  const wrong = index === 4;
  const top = BASE - 3 * UNIT;

  // 장면마다 칸이 놓이는 자리. 큐(위), 내려오는 중, 탑에 쌓임.
  const spot = (center: number, i: number): [number, number] => {
    if (index === 0) return [W / 2 + (i - 1) * (BLOCK_W + 10), 58];
    if (index === 1) return [center + (i - 1) * 34, 158 + i * 26];
    return [center, BASE - (i + 1) * UNIT + UNIT / 2];
  };

  return (
    <svg viewBox={`0 0 ${W} ${H}`} role="img" aria-label={frames[index].title} className="recon-stage">
      <SoftShadow />

      {/* 큐 */}
      <rect x={130} y={22} width={460} height={72} rx={18} className="r-queue" />
      <text x={150} y={16} className="r-label">큐</text>
      {LABELS.map((l, i) => (
        <g key={l} style={move(W / 2 + (i - 1) * (BLOCK_W + 10), 58)} className="r-ghost">
          <rect x={-BLOCK_W / 2} y={-22} width={BLOCK_W} height={44} rx={10} />
          <text textAnchor="middle" dy="5">{l}</text>
        </g>
      ))}

      {/* 바닥과 탑의 이름 */}
      <line x1={110} y1={BASE + 2} x2={318} y2={BASE + 2} className="r-ground" />
      <line x1={402} y1={BASE + 2} x2={610} y2={BASE + 2} className="r-ground" />
      <text x={LEFT} y={BASE + 28} textAnchor="middle" className="r-name agg">집계</text>
      <text x={LEFT} y={BASE + 46} textAnchor="middle" className="r-sub">워커가 더한 값</text>
      <text x={RIGHT} y={BASE + 28} textAnchor="middle" className="r-name raw">원본</text>
      <text x={RIGHT} y={BASE + 46} textAnchor="middle" className="r-sub">그대로 보관한 것</text>

      {/* 어긋난 한 조각: 집계 탑 위에 얹힌다 */}
      <g style={{ ...move(LEFT, top - 7), ...fade(wrong) }} className="r-extra">
        <rect x={-BLOCK_W / 2} y={-6} width={BLOCK_W} height={12} rx={4} />
        <text x={BLOCK_W / 2 + 10} y={4}>+1</text>
      </g>

      {/* 집계: 쌓이면 한 덩어리가 된다 */}
      {LABELS.map((l, i) => {
        const [x, y] = spot(LEFT, i);
        return (
          <g key={l} style={move(x, y)} className={`r-block agg${stacked ? " merged" : ""}`} filter={stacked ? undefined : "url(#m-shadow)"}>
            <rect x={-BLOCK_W / 2} y={-UNIT / 2 + (stacked ? 0 : 5)} width={BLOCK_W} height={stacked ? UNIT : UNIT - 10} rx={stacked ? 0 : 10} />
            <text textAnchor="middle" dy="5" style={fade(!stacked)}>{l}</text>
          </g>
        );
      })}
      <text x={LEFT} y={BASE - 1.5 * UNIT + 9} textAnchor="middle" className="r-total" style={fade(stacked)}>
        {wrong ? "301" : "300"}
      </text>

      {/* 원본: 한 건씩 그대로 */}
      {LABELS.map((l, i) => {
        const [x, y] = spot(RIGHT, i);
        return (
          <g key={l} style={move(x, y)} className="r-block raw" filter="url(#m-shadow)">
            <rect x={-BLOCK_W / 2} y={-UNIT / 2 + 4} width={BLOCK_W} height={UNIT - 8} rx={10} />
            <text textAnchor="middle" dy="5">{l} · 100</text>
          </g>
        );
      })}

      {/* 높이를 견주는 선 */}
      <g style={fade(compared)} className={wrong ? "r-level bad" : "r-level good"}>
        <line x1={LEFT + BLOCK_W / 2 + 8} y1={top} x2={RIGHT - BLOCK_W / 2 - 8} y2={top} />
        <circle cx={W / 2} cy={top} r={22} />
        <text x={W / 2} y={top + 8} textAnchor="middle">{wrong ? "≠" : "="}</text>
      </g>
      <text x={RIGHT + BLOCK_W / 2 + 12} y={top + 5} className="r-total small" style={fade(compared)}>300</text>

      {/* 결과 */}
      <g style={fade(compared)} className={wrong ? "r-result bad" : "r-result good"}>
        <rect x={W / 2 - 74} y={BASE - 62} width={148} height={40} rx={20} filter="url(#m-shadow)" />
        <text x={W / 2} y={BASE - 36} textAnchor="middle">{wrong ? "마감 멈춤" : "맞음 · 마감 가능"}</text>
      </g>
    </svg>
  );
}
