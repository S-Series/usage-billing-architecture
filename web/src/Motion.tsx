import { useEffect, useMemo, useState, type ReactNode } from "react";

/**
 * 처리 과정을 느리게 재생하는 도식.
 * 상자(Node)는 위에서 아래로 놓이고, 이벤트는 점(Token)으로 상자 사이를 옮겨 다닌다.
 * 장면(Frame)마다 점의 위치와 상자의 글을 정해 두면, 장면이 바뀔 때 점이 새 위치로 천천히 움직인다.
 */
export type Tone = "ok" | "warn" | "dead" | "dim" | "accent";

export interface Node {
  id: string;
  title: string;
  x: number;
  y: number;
  w: number;
  h?: number;
}

export interface NodeState {
  state?: string;
  tone?: Tone;
  lines?: string[];
}

export interface Token {
  id: string;
  label: string;
  at: string;
  slot: number;
  tone?: "event" | "dup" | "late" | "lost" | "sum";
}

export interface Frame {
  title: string;
  text: string;
  /** 결정적인 순간. 더 느리게 재생하고 왜 그런지를 함께 보여 준다. */
  why?: string;
  nodes?: Record<string, NodeState>;
  tokens: Token[];
}

export interface Scene {
  height: number;
  nodes: Node[];
  edges: [string, string][];
  frames: Frame[];
}

const WIDTH = 720;

/** 글자가 길면 점을 알약 모양으로 늘린다. */
function tokenWidth(label: string): number {
  const text = [...label].reduce((w, ch) => w + (ch.charCodeAt(0) > 0x2e80 ? 13 : 8), 0);
  return Math.max(26, text + 14);
}

const NODE_H = 100;
const NORMAL_MS = 2800;
const KEY_MS = 5200;

export interface Caption {
  title: string;
  text: string;
  why?: string;
}

/**
 * 재생 틀. 장면을 넘기는 일과 조작 단추, 한 줄 설명을 맡는다. 그림은 children이 그린다.
 * 그림만 보고도 뜻이 통해야 하므로 설명은 한 줄만 보이고, 나머지는 "자세히"에 접어 둔다.
 */
export function Player(props: {
  frames: Caption[];
  note?: string;
  children: (index: number, moveMs: number) => ReactNode;
}) {
  const { frames } = props;
  const [index, setIndex] = useState(0);
  const [playing, setPlaying] = useState(
    () => !window.matchMedia?.("(prefers-reduced-motion: reduce)").matches,
  );
  const [slow, setSlow] = useState(false);
  const last = frames.length - 1;
  const frame = frames[index];
  const factor = slow ? 2 : 1;

  useEffect(() => {
    if (!playing) return;
    if (index >= last) {
      setPlaying(false);
      return;
    }
    const timer = setTimeout(() => setIndex((i) => Math.min(last, i + 1)), (frame.why ? KEY_MS : NORMAL_MS) * factor);
    return () => clearTimeout(timer);
  }, [playing, index, last, frame.why, factor]);

  const moveMs = (frame.why ? 1700 : 1100) * factor;
  const go = (next: number) => {
    setPlaying(false);
    setIndex(Math.max(0, Math.min(last, next)));
  };

  return (
    <div className="motion">
      <div className={frame.why ? "motion-caption key" : "motion-caption"} aria-live="polite">
        <span className="motion-step">{index + 1}</span>
        <p className="motion-title">{frame.title}</p>
        {frame.why && <span className="motion-key">핵심</span>}
      </div>

      <div className="motion-stage">{props.children(index, moveMs)}</div>

      <div className="motion-bar">
        <button className="icon" onClick={() => go(index - 1)} disabled={index === 0} aria-label="이전 장면">‹</button>
        <button
          className="primary"
          onClick={() => {
            if (index >= last) setIndex(0);
            setPlaying(!playing);
          }}
        >
          {playing ? "멈춤" : index >= last ? "다시 보기" : "재생"}
        </button>
        <button className="icon" onClick={() => go(index + 1)} disabled={index === last} aria-label="다음 장면">›</button>
        <div className="motion-dots">
          {frames.map((f, i) => (
            <button
              key={i}
              className={`dot${i === index ? " current" : i < index ? " done" : ""}${f.why ? " key" : ""}`}
              onClick={() => go(i)}
              title={`${i + 1}. ${f.title}`}
              aria-label={`${i + 1}번째 장면: ${f.title}`}
            />
          ))}
        </div>
        <label className="motion-slow">
          <input type="checkbox" checked={slow} onChange={(e) => setSlow(e.target.checked)} /> 더 느리게
        </label>
      </div>

      <details className="motion-more">
        <summary>이 장면 자세히</summary>
        <p>{frame.text}</p>
        {frame.why && (
          <p className="motion-why">
            <strong>왜:</strong> {frame.why}
          </p>
        )}
      </details>
      <p className="muted motion-note">
        {props.note ?? "느리게 다시 그린 그림입니다. 실제로는 한 묶음이 수십 밀리초 안에 지나가며, 이 그림의 속도는 측정한 속도가 아닙니다."}
      </p>
    </div>
  );
}

export default function Motion({ scene }: { scene: Scene }) {
  return <Player frames={scene.frames}>{(index, moveMs) => <Stage scene={scene} index={index} moveMs={moveMs} />}</Player>;
}

function Stage({ scene, index, moveMs }: { scene: Scene; index: number; moveMs: number }) {
  const last = scene.frames.length - 1;
  const frame = scene.frames[index];

  // 상자의 글은 앞 장면에서 정한 것이 이어진다.
  const nodeStates = useMemo(() => {
    const merged: Record<string, NodeState> = {};
    for (let i = 0; i <= index; i++) {
      const changes = scene.frames[i].nodes ?? {};
      for (const id of Object.keys(changes)) merged[id] = { ...merged[id], ...changes[id] };
    }
    return merged;
  }, [scene, index]);

  // 점은 장면에 없을 때에도 마지막 자리에 투명하게 남겨 두어, 다시 나타날 때 그 자리에서 움직이게 한다.
  const tokens = useMemo(() => {
    const byId = new Map<string, { token: Token; visible: boolean }>();
    for (let i = 0; i <= last; i++) {
      for (const t of scene.frames[i].tokens) {
        if (!byId.has(t.id)) byId.set(t.id, { token: t, visible: false });
      }
    }
    for (let i = 0; i <= index; i++) {
      const present = new Set(scene.frames[i].tokens.map((t) => t.id));
      for (const t of scene.frames[i].tokens) byId.set(t.id, { token: t, visible: true });
      for (const [id, entry] of byId) if (!present.has(id)) byId.set(id, { ...entry, visible: false });
    }
    return [...byId.values()];
  }, [scene, index, last]);

  const nodeById = new Map(scene.nodes.map((n) => [n.id, n]));

  return (
    <svg viewBox={`0 0 ${WIDTH} ${scene.height}`} role="img" aria-label={frame.title}>
      <SoftShadow />
      {scene.edges.map(([from, to]) => {
        const a = nodeById.get(from)!;
        const b = nodeById.get(to)!;
        const x1 = a.x + a.w / 2;
        const y1 = a.y + (a.h ?? NODE_H);
        const x2 = b.x + b.w / 2;
        const y2 = b.y;
        const mid = (y1 + y2) / 2;
        return (
          <g key={`${from}-${to}`}>
            <path d={`M${x1},${y1} C${x1},${mid} ${x2},${mid} ${x2},${y2 - 7}`} className="m-edge" />
            <polygon points={`${x2 - 5},${y2 - 8} ${x2 + 5},${y2 - 8} ${x2},${y2 - 1}`} className="m-arrow" />
          </g>
        );
      })}
      {scene.nodes.map((n) => {
        const s = nodeStates[n.id] ?? {};
        const h = n.h ?? NODE_H;
        const state = s.state ?? "";
        const chipW = [...state].reduce((w, ch) => w + (ch.charCodeAt(0) > 0x2e80 ? 12 : 7), 0) + 18;
        return (
          <g key={n.id} className={`m-node ${s.tone ?? "ok"}`}>
            <rect x={n.x} y={n.y} width={n.w} height={h} rx={16} className="m-frame" filter="url(#m-shadow)" />
            <text x={n.x + 16} y={n.y + 25} className="m-title">{n.title}</text>
            {state && (
              <>
                <rect x={n.x + n.w - chipW - 10} y={n.y + 10} width={chipW} height={22} rx={11} className="m-chip" />
                <text x={n.x + n.w - 10 - chipW / 2} y={n.y + 25} textAnchor="middle" className="m-state">{state}</text>
              </>
            )}
            {(s.lines ?? []).slice(0, 2).map((line, i) => (
              <text key={i} x={n.x + 16} y={n.y + 45 + i * 16} className="m-line">{line}</text>
            ))}
          </g>
        );
      })}
      {tokens.map(({ token, visible }) => {
        const n = nodeById.get(token.at)!;
        const x = n.x + 28 + token.slot * 31;
        const y = n.y + (n.h ?? NODE_H) - 20;
        return (
          <g
            key={token.id}
            className={`m-token ${token.tone ?? "event"}`}
            style={{
              transform: `translate(${x}px, ${y}px)`,
              opacity: visible ? 1 : 0,
              transition: `transform ${moveMs}ms cubic-bezier(0.5, 0, 0.15, 1), opacity ${Math.round(moveMs * 0.6)}ms`,
            }}
          >
            <rect x={-tokenWidth(token.label) / 2} y={-13} width={tokenWidth(token.label)} height={26} rx={13} />
            <text textAnchor="middle" dy="4.5">{token.label}</text>
          </g>
        );
      })}
    </svg>
  );
}

export function SoftShadow() {
  return (
    <defs>
      <filter id="m-shadow" x="-10%" y="-20%" width="120%" height="150%">
        <feDropShadow dx="0" dy="3" stdDeviation="5" floodColor="#1d2b4f" floodOpacity="0.10" />
      </filter>
    </defs>
  );
}
