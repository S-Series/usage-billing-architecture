import type { Overview } from "./api";

type Operation = NonNullable<Overview["operation"]>;

const MARK: Record<Operation["steps"][number]["state"], string> = {
  WAITING: "",
  RUNNING: "지금",
  DONE: "✓",
  SKIPPED: "건너뜀",
  BLOCKED: "막힘",
};

const END: Record<string, string> = {
  DONE: "끝남",
  STOPPED: "중간에 끝냄",
  BLOCKED: "시스템이 막음",
  FAILED: "오류",
};

/**
 * "운영 중이라면". 버튼 하나로 지난 한 달을 몇 분에 흘려보낸다.
 * 보이는 글과 숫자는 모두 서버가 실제로 한 일과 그 결과다.
 */
export default function OperationCard(props: {
  data: Overview;
  busy: boolean;
  run: (label: string, path: string) => void;
}) {
  const { data, busy, run } = props;
  const op = data.operation;
  const active = op?.state === "RUNNING" || op?.state === "PAUSED";
  const bulkActive = data.bulk?.state === "SENDING" || data.bulk?.state === "CATCHING_UP";
  return (
    <section className={active ? "card operation live" : "card operation"}>
      <div className="op-head">
        <div>
          <h2>실제로 운영되고 있다면</h2>
          <p className="muted">
            지난 한 달을 약 2분으로 줄여 흘려보냅니다. 연출이 아니라 실제 이벤트가 아래의 큐와 워커와 DB를 지나갑니다. 한 번에
            최대 {(op?.maxEvents ?? 120000).toLocaleString("ko-KR")}건을 보냅니다.
          </p>
        </div>
        <div className="buttons" data-visitor-ok>
          {!active && (
            <button disabled={busy || bulkActive} onClick={() => run("운영 시작", "/v1/demo/operation/start")}>
              {op ? "다시 운영 시작" : "운영 시작"}
            </button>
          )}
          {op?.state === "RUNNING" && (
            <button disabled={busy} onClick={() => run("멈춤", "/v1/demo/operation/pause")}>
              멈춤
            </button>
          )}
          {op?.state === "PAUSED" && (
            <button disabled={busy} onClick={() => run("이어 하기", "/v1/demo/operation/resume")}>
              이어 하기
            </button>
          )}
          {active && (
            <button className="warn" disabled={busy} onClick={() => run("끝내기", "/v1/demo/operation/stop")}>
              끝내기
            </button>
          )}
        </div>
      </div>

      {op && (
        <>
          <p className={`op-line ${op.state.toLowerCase()}`}>
            <span className="op-badge">
              {active ? `${op.month} · ${op.day}일째${op.state === "PAUSED" ? " · 멈춤" : ""}` : `${op.month} · ${END[op.state]}`}
            </span>
            {op.line}
          </p>
          {op.reasons.length > 0 && (
            <ul className="op-reasons">
              {op.reasons.map((r) => (
                <li key={r}>{r}</li>
              ))}
            </ul>
          )}
          {op.state === "BLOCKED" && (
            <p className="muted">
              데이터는 건드리지 않았습니다. 위의 이유를 풀고 아래의 마감 버튼으로 직접 마감하거나, 운영을 다시 시작할 수 있습니다.
            </p>
          )}
          <ol className="op-steps">
            {op.steps.map((s) => (
              <li key={s.key} className={s.state.toLowerCase()}>
                <span className="op-mark">{MARK[s.state]}</span>
                <span className="op-title">{s.title}</span>
                {s.result && <span className="op-result">{s.result}</span>}
              </li>
            ))}
          </ol>
          <p className="muted op-foot">
            보낸 이벤트 {op.sent.toLocaleString("ko-KR")}건
            {op.notAccepted > 0 && `, 접수되지 않은 것 ${op.notAccepted.toLocaleString("ko-KR")}건`}
            {op.source && ` · 평소 트래픽: ${op.source}`}
          </p>
        </>
      )}
    </section>
  );
}
