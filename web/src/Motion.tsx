import { useEffect, useMemo, useState } from "react";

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
  return Math.max(24, text + 12);
}

const NODE_H = 92;
const NORMAL_MS = 2800;
const KEY_MS = 5200;

export default function Motion({ scene }: { scene: Scene }) {
  const [index, setIndex] = useState(0);
  const [playing, setPlaying] = useState(
    () => !window.matchMedia?.("(prefers-reduced-motion: reduce)").matches,
  );
  const [slow, setSlow] = useState(false);
  const last = scene.frames.length - 1;
  const frame = scene.frames[index];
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
  const moveMs = (frame.why ? 1700 : 1100) * factor;

  const go = (next: number) => {
    setPlaying(false);
    setIndex(Math.max(0, Math.min(last, next)));
  };

  return (
    <div className="motion">
      <div className="motion-controls">
        <button onClick={() => go(0)} title="처음으로">⏮ 처음</button>
        <button onClick={() => go(index - 1)} disabled={index === 0}>◀ 이전</button>
        <button
          className="primary"
          onClick={() => {
            if (index >= last) setIndex(0);
            setPlaying(!playing);
          }}
        >
          {playing ? "⏸ 멈춤" : index >= last ? "↻ 다시 보기" : "▶ 재생"}
        </button>
        <button onClick={() => go(index + 1)} disabled={index === last}>다음 ▶</button>
        <label className="motion-slow">
          <input type="checkbox" checked={slow} onChange={(e) => setSlow(e.target.checked)} /> 더 느리게
        </label>
        <span className="motion-count">
          {index + 1} / {last + 1}
        </span>
      </div>

      <svg viewBox={`0 0 ${WIDTH} ${scene.height}`} role="img" aria-label={frame.title}>
        {scene.edges.map(([from, to]) => {
          const a = nodeById.get(from)!;
          const b = nodeById.get(to)!;
          const x1 = a.x + a.w / 2;
          const y1 = a.y + (a.h ?? NODE_H);
          const x2 = b.x + b.w / 2;
          const y2 = b.y;
          return (
            <g key={`${from}-${to}`}>
              <line x1={x1} y1={y1} x2={x2} y2={y2 - 6} className="m-edge" />
              <polygon points={`${x2 - 5},${y2 - 8} ${x2 + 5},${y2 - 8} ${x2},${y2}`} className="m-arrow" />
            </g>
          );
        })}
        {scene.nodes.map((n) => {
          const s = nodeStates[n.id] ?? {};
          const h = n.h ?? NODE_H;
          return (
            <g key={n.id} className={`m-node ${s.tone ?? "ok"}`}>
              <rect x={n.x} y={n.y} width={n.w} height={h} rx={10} className="m-frame" />
              <text x={n.x + 12} y={n.y + 20} className="m-title">{n.title}</text>
              {s.state && (
                <text x={n.x + n.w - 12} y={n.y + 20} textAnchor="end" className="m-state">{s.state}</text>
              )}
              {(s.lines ?? []).map((line, i) => (
                <text key={i} x={n.x + 12} y={n.y + 38 + i * 15} className="m-line">{line}</text>
              ))}
            </g>
          );
        })}
        {tokens.map(({ token, visible }) => {
          const n = nodeById.get(token.at)!;
          const x = n.x + 22 + token.slot * 29;
          const y = n.y + (n.h ?? NODE_H) - 17;
          return (
            <g
              key={token.id}
              className={`m-token ${token.tone ?? "event"}`}
              style={{
                transform: `translate(${x}px, ${y}px)`,
                opacity: visible ? 1 : 0,
                transition: `transform ${moveMs}ms cubic-bezier(0.45, 0, 0.25, 1), opacity ${Math.round(moveMs * 0.6)}ms`,
              }}
            >
              <rect x={-tokenWidth(token.label) / 2} y={-12} width={tokenWidth(token.label)} height={24} rx={12} />
              <text textAnchor="middle" dy="4">{token.label}</text>
            </g>
          );
        })}
      </svg>

      <div className={frame.why ? "motion-caption key" : "motion-caption"} aria-live="polite">
        <p className="motion-title">
          <span className="motion-step">{index + 1}</span>
          {frame.title}
          {frame.why && <span className="badge stop">결정적인 순간</span>}
        </p>
        <p className="motion-text">{frame.text}</p>
        {frame.why && (
          <p className="motion-why">
            <strong>왜:</strong> {frame.why}
          </p>
        )}
      </div>
      <div className="motion-dots">
        {scene.frames.map((f, i) => (
          <button
            key={i}
            className={i === index ? "dot current" : f.why ? "dot key" : "dot"}
            onClick={() => go(i)}
            title={`${i + 1}. ${f.title}`}
            aria-label={`${i + 1}번째 장면: ${f.title}`}
          />
        ))}
      </div>
      <p className="muted motion-note">
        느리게 다시 그린 그림입니다. 실제로는 한 묶음이 수십 밀리초 안에 지나가며, 이 그림의 속도는 측정한 속도가 아닙니다. 점 하나가
        이벤트 한 건입니다.
      </p>
    </div>
  );
}
