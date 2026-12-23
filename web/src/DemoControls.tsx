import { useState, type ReactNode } from "react";
import { operatorLogin, operatorSignOut, post, type Me, type Overview } from "./api";

const COUNTS = [1000, 10000, 100000, 1000000];
const n = (v: number) => v.toLocaleString("ko-KR");

function Group(props: { title: string; hint: string; children: ReactNode; danger?: boolean }) {
  return (
    <div className={props.danger ? "demo-group danger" : "demo-group"}>
      <div className="demo-group-head">
        <strong>{props.title}</strong>
        <span>{props.hint}</span>
      </div>
      <div className="demo-group-body">{props.children}</div>
    </div>
  );
}

/**
 * 시연 조작. 하는 일의 흐름대로 네 묶음으로 둔다: 사용량 보내기, 고장 내기, 마감과 청구, 정리.
 * 색의 뜻: 파란 채움은 흐름을 앞으로 보내는 일, 흰 바탕은 보조, 주황 테두리는 일부러 고장 내는 일, 빨간 테두리는 되돌릴 수 없는 일.
 */
export default function DemoControls(props: {
  data: Overview;
  busy: boolean;
  notice: string | null;
  run: (label: string, action: () => Promise<unknown>) => void;
  me: Me | null;
  onAccessChange: () => void;
}) {
  const { data, busy, run, notice, me } = props;
  const [password, setPassword] = useState("");
  const [loginError, setLoginError] = useState<string | null>(null);
  const isOperator = !me || me.open || me.role === "OPERATOR";
  const [count, setCount] = useState(10000);
  const sending = data.bulk?.state === "SENDING";
  const bulkActive = sending || data.bulk?.state === "CATCHING_UP";
  const opActive = data.operation?.state === "RUNNING" || data.operation?.state === "PAUSED";
  const quiet = !bulkActive && data.queue.waiting === 0 && data.archive.behind === 0;
  const open = data.periods.filter((p) => p.status === "OPEN");
  const jump = (id: string) => document.getElementById(id)?.scrollIntoView({ behavior: "smooth", block: "start" });

  if (!data.demoEnabled) {
    return (
      <section className="controls">
        <h2>시연 조작</h2>
        <p className="muted">시연 조작은 서버를 APP_DEMO_ENABLED=true 로 띄웠을 때만 켜집니다.</p>
        {notice && <p className="notice">{notice}</p>}
      </section>
    );
  }

  if (!isOperator) {
    return (
      <section className="controls demo">
        <h2>시연 조작</h2>
        <p className="demo-locked">
          방문자는 화면을 모두 볼 수 있고, <strong>운영 시작</strong>과 첫 화면의 네 가지 시연을 직접 해 볼 수 있습니다. 대량 전송, 마감, 번복,
          완전 초기화는 운영자만 합니다. 버튼을 숨기는 것과 별개로, 서버가 요청마다 확인합니다.
        </p>
        {me?.operatorLogin ? (
          <form
            className="demo-login"
            onSubmit={async (e) => {
              e.preventDefault();
              setLoginError(null);
              try {
                await operatorLogin(password);
                setPassword("");
                props.onAccessChange();
              } catch (err) {
                setLoginError(err instanceof Error ? err.message : String(err));
              }
            }}
          >
            <input
              type="password"
              autoComplete="current-password"
              placeholder="운영자 비밀번호"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
            />
            <button disabled={!password}>운영자로 들어가기</button>
          </form>
        ) : (
          <p className="muted">이 서버에는 운영자 비밀번호가 설정되어 있지 않습니다.</p>
        )}
        {loginError && <p className="notice demo-notice">{loginError}</p>}
        {notice && <p className="notice demo-notice">{notice}</p>}
      </section>
    );
  }

  return (
    <section className="controls demo">
      {me && !me.open && (
        <p className="demo-operator">
          운영자로 들어와 있습니다.
          <button
            className="sub"
            onClick={() => {
              operatorSignOut();
              props.onAccessChange();
            }}
          >
            나가기
          </button>
        </p>
      )}
      <div className="demo-head">
        <h2>시연 조작</h2>
        <p className="demo-legend">
          <i className="k-go" /> 흐름을 앞으로 <i className="k-sub" /> 보조 <i className="k-break" /> 일부러 고장 <i className="k-danger" /> 되돌릴 수 없음
        </p>
      </div>

      <Group title="1. 사용량 보내기" hint="실제 이벤트가 수집 서버로 들어갑니다">
        <button disabled={busy} onClick={() => run("정답표 7건 넣기", () => post("/v1/demo/answer-table"))}>
          정답표 7건 넣기
        </button>
        <span className="demo-combo">
          <select value={count} disabled={busy || bulkActive} onChange={(e) => setCount(Number(e.target.value))} aria-label="보낼 건수">
            {COUNTS.map((c) => (
              <option key={c} value={c}>
                {n(c)}건
              </option>
            ))}
          </select>
          <button disabled={busy || bulkActive || opActive} onClick={() => run(`${n(count)}건 보내기 시작`, () => post("/v1/demo/bulk", { count }))}>
            한꺼번에 보내기
          </button>
        </span>
        {sending && (
          <button className="break" disabled={busy} onClick={() => run("대량 전송 멈춤", () => post("/v1/demo/bulk/stop"))}>
            보내기 멈추기
          </button>
        )}
        <button className="sub" disabled={busy} onClick={() => run("늦은 사용량 보내기", () => post("/v1/demo/late-event"))}>
          1월에 쓴 늦은 사용량 1건
        </button>
        <button className="sub" disabled={busy} onClick={() => run("고객 B 이벤트 보내기", () => post("/v1/demo/tenant-b"))}>
          고객 B의 사용량 5건
        </button>
      </Group>

      <Group title="2. 고장 내기" hint="시스템이 스스로 막는지 봅니다">
        {data.worker.workers.length > 1 && (
          <span className="demo-workers">
            <em>워커</em>
            {data.worker.workers.map((w, i) => (
              <button
                key={w.name}
                className={w.running ? "worker up" : "worker down"}
                disabled={busy}
                title={w.running ? `워커 ${i + 1} 죽이기` : `워커 ${i + 1} 되살리기`}
                onClick={() =>
                  w.running
                    ? run(`워커 ${i + 1} 강제 종료`, () => post(`/v1/demo/worker/${i + 1}/kill`))
                    : run(`워커 ${i + 1} 되살리기`, () => post(`/v1/demo/worker/${i + 1}/start`))
                }
              >
                {i + 1}
                <small>{w.running ? "죽이기" : "살리기"}</small>
              </button>
            ))}
          </span>
        )}
        {data.worker.present &&
          (data.worker.running ? (
            <button className="break" disabled={busy} onClick={() => run("워커 멈춤", () => post("/v1/demo/worker/stop"))}>
              워커 모두 멈추기
            </button>
          ) : (
            <button disabled={busy} onClick={() => run("워커 재개", () => post("/v1/demo/worker/start"))}>
              워커 모두 다시 켜기
            </button>
          ))}
        <button className="break" disabled={busy} onClick={() => run("이중 청구 보내기", () => post("/v1/demo/double-charge"))}>
          같은 호출을 다른 ID로 한 번 더
        </button>
        <button className="break" disabled={busy} onClick={() => run("집계에 오차 넣기", () => post("/v1/demo/drift"))}>
          집계에 토큰 1개 몰래 더하기
        </button>
        <button className="sub" disabled={busy} onClick={() => run("오차 되돌리기", () => post("/v1/demo/drift/undo"))}>
          더한 토큰 되돌리기
        </button>
      </Group>

      <Group title="3. 마감과 청구" hint="맞춰 본 뒤에만 마감됩니다">
        <button disabled={busy} onClick={() => run("대사", () => post("/v1/reconciliations"))}>
          대사 돌리기
        </button>
        {open.map((p) => (
          <button key={p.periodId} disabled={busy} onClick={() => run(`${p.periodId} 마감`, () => post(`/v1/periods/${p.periodId}/close`))}>
            {p.periodId} 마감
          </button>
        ))}
        {open.length === 0 && <span className="demo-none">마감할 달이 없습니다</span>}
        <button className="sub" disabled={busy} onClick={() => jump("pay")}>
          결제와 오류 청구 ↓
        </button>
        <button className="sub" disabled={busy} onClick={() => jump("reversal")}>
          번복과 환불 ↓
        </button>
      </Group>

      <Group title="4. 정리" hint="토스 쪽에 남은 결제와 취소 기록은 지워지지 않습니다" danger>
        <button
          className="sub"
          disabled={busy || !quiet}
          title={quiet ? undefined : "큐와 원본 보관이 다 따라잡은 뒤에 지울 수 있습니다"}
          onClick={() => {
            if (window.confirm("대량 전송으로 생긴 가상 고객의 기록을 집계와 원본 보관소에서 지웁니다. 정답표의 고객과 청구서는 그대로 둡니다. 지울까요?")) {
              run("대량 전송 기록 지우기", () => post("/v1/demo/bulk/clear"));
            }
          }}
        >
          대량 전송 기록 지우기
        </button>
        <span className="demo-spacer" />
        <button
          className="danger"
          disabled={busy || bulkActive || opActive}
          onClick={() => {
            if (
              window.confirm(
                "시연 데이터를 모두 지우고 처음 상태로 돌립니다.\n\n지워지는 것: 사용량과 집계, 청구서, 마감 기록, 결제와 환불 기록, 번복 기록, 대사 결과, 원본 보관소\n남는 것: 단가표와 고객\n\n되돌릴 수 없습니다. 결제 회사(토스) 쪽에 남은 결제와 취소 기록은 지워지지 않습니다. 지울까요?",
              )
            ) {
              run("완전 초기화", () => post("/v1/demo/reset"));
            }
          }}
        >
          완전 초기화
        </button>
      </Group>

      {notice && <p className="notice demo-notice">{notice}</p>}
    </section>
  );
}
