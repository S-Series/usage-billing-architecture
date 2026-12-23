import { useCallback, useEffect, useRef, useState } from "react";
import { Link } from "./router";
import { topics } from "./topics";
import { getOverview, post, type BulkStatus, type Checkout, type Invoice, type Overview, type Settlement } from "./api";
import { openTossPaymentWindow, takeTossReturn } from "./toss";
import Diagram, { type Rates } from "./Diagram";
import OperationCard from "./Operation";

const TENANT = "tenant_A";
const METRIC: Record<string, string> = { input_tokens: "입력 토큰", output_tokens: "출력 토큰" };

export default function App() {
  const [data, setData] = useState<Overview | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const [rates, setRates] = useState<Rates>({ into: [], outOf: [] });
  const previous = useRef<{ at: number; data: Overview } | null>(null);

  const refresh = useCallback(async () => {
    try {
      const next = await getOverview();
      const at = performance.now();
      const prev = previous.current;
      // 처리 속도는 앞서 읽은 값과의 차이를 지난 시간으로 나눈 것이다.
      if (prev && at - prev.at > 200) {
        const seconds = (at - prev.at) / 1000;
        const before = new Map(prev.data.queue.partitions.map((p) => [p.partition, p]));
        const perSecond = (now: number, was: number | undefined) => Math.max(0, now - (was ?? now)) / seconds;
        setRates({
          into: next.queue.partitions.map((p) => perSecond(p.endOffset, before.get(p.partition)?.endOffset)),
          outOf: next.queue.partitions.map((p) => perSecond(p.bookmark, before.get(p.partition)?.bookmark)),
        });
      }
      if (!prev || at - prev.at > 200) previous.current = { at, data: next };
      setData(next);
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  }, []);

  // 1초마다 서버의 현재 숫자를 다시 읽는다.
  useEffect(() => {
    refresh();
    const timer = setInterval(refresh, 1000);
    return () => clearInterval(timer);
  }, [refresh]);

  // 토스 결제창에서 돌아왔으면 주소에 붙어 온 값으로 서버에 결제 확정을 요청한다.
  useEffect(() => {
    const back = takeTossReturn();
    if (!back) return;
    if (back.kind === "success") {
      run("결제 확정", () =>
        post("/v1/payments/confirm", { orderId: back.orderId, paymentKey: back.paymentKey, amount: back.amount }),
      );
    } else {
      const report = back.orderId
        ? post("/v1/payments/fail", { orderId: back.orderId, code: back.code, message: back.message })
        : Promise.resolve();
      report.finally(() => setNotice(`결제 실패: 결제창에서 승인되지 않았습니다 (${back.code} ${back.message})`));
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const run = async (label: string, action: () => Promise<unknown>) => {
    setBusy(true);
    setNotice(null);
    try {
      await action();
      setNotice(`${label} 완료`);
    } catch (e) {
      setNotice(`${label} 실패: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setBusy(false);
      refresh();
    }
  };

  const close = (periodId: string) => run(`${periodId} 마감`, () => post(`/v1/periods/${periodId}/close`));

  return (
    <main>
      <header>
        <h1>사용량 과금 흐름</h1>
        <p className="sub">
          화면의 숫자는 모두 서버가 큐와 DB에서 지금 읽은 값입니다. 1초마다 새로 읽습니다.
        </p>
        <p className="why-links">
          <span className="muted">단계마다 왜 그렇게 했는지:</span>
          {topics.map((topic) => (
            <Link key={topic.slug} to={`/why/${topic.slug}`}>
              {topic.title}
            </Link>
          ))}
        </p>
        {error && <p className="alert">서버에 연결하지 못했습니다 ({error}). 서버가 켜져 있는지 확인하세요.</p>}
      </header>

      {data && (
        <>
          <section className="controls">
            <h2>시연 조작</h2>
            {data.demoEnabled ? (
              <div className="buttons">
                <button disabled={busy} onClick={() => run("정답표 7건 넣기", () => post("/v1/demo/answer-table"))}>
                  정답표 7건 넣기
                </button>
                {data.worker.present &&
                  (data.worker.running ? (
                    <button disabled={busy} className="warn" onClick={() => run("워커 멈춤", () => post("/v1/demo/worker/stop"))}>
                      워커 모두 멈추기
                    </button>
                  ) : (
                    <button disabled={busy} onClick={() => run("워커 재개", () => post("/v1/demo/worker/start"))}>
                      워커 모두 다시 켜기
                    </button>
                  ))}
                {data.worker.workers.length > 1 &&
                  data.worker.workers.map((w, i) =>
                    w.running ? (
                      <button key={w.name} disabled={busy} className="warn" onClick={() => run(`워커 ${i + 1} 강제 종료`, () => post(`/v1/demo/worker/${i + 1}/kill`))}>
                        워커 {i + 1} 죽이기
                      </button>
                    ) : (
                      <button key={w.name} disabled={busy} onClick={() => run(`워커 ${i + 1} 되살리기`, () => post(`/v1/demo/worker/${i + 1}/start`))}>
                        워커 {i + 1} 되살리기
                      </button>
                    ),
                  )}
                {[1000, 10000, 100000, 1000000].map((count) => (
                  <button
                    key={count}
                    disabled={busy || data.bulk?.state === "SENDING" || data.bulk?.state === "CATCHING_UP"}
                    onClick={() => run(`${count.toLocaleString("ko-KR")}건 보내기 시작`, () => post("/v1/demo/bulk", { count }))}
                  >
                    {count.toLocaleString("ko-KR")}건 보내기
                  </button>
                ))}
                {data.bulk?.state === "SENDING" && (
                  <button className="warn" disabled={busy} onClick={() => run("대량 전송 멈춤", () => post("/v1/demo/bulk/stop"))}>
                    보내기 멈추기
                  </button>
                )}
                {data.bulk?.state !== "SENDING" && data.bulk?.state !== "CATCHING_UP" && data.queue.waiting === 0 && data.archive.behind === 0 && (
                  <button
                    className="warn"
                    disabled={busy}
                    onClick={() => {
                      if (window.confirm("대량 전송으로 생긴 가상 고객의 기록을 집계와 원본 보관소에서 지웁니다. 정답표의 고객과 청구서는 그대로 둡니다. 지울까요?")) {
                        run("대량 전송 기록 지우기", () => post("/v1/demo/bulk/clear"));
                      }
                    }}
                  >
                    대량 전송 기록 지우기
                  </button>
                )}
                <button disabled={busy} onClick={() => run("늦은 사용량 보내기", () => post("/v1/demo/late-event"))}>
                  1월에 쓴 늦은 사용량 1건 보내기
                </button>
                <button
                  className="warn"
                  disabled={busy || data.bulk?.state === "SENDING" || data.bulk?.state === "CATCHING_UP"}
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
              </div>
            ) : (
              <p className="muted">시연 조작은 서버를 APP_DEMO_ENABLED=true 로 띄웠을 때만 켜집니다.</p>
            )}
            {data.demoEnabled && (
              <p className="muted">
                완전 초기화는 시연 데이터를 모두 지우고 단가표와 고객만 남깁니다. 큐에 기다리는 건이 있거나 대량 전송 중이면 받지
                않습니다. 결제 회사(토스) 쪽에 남은 결제와 취소 기록은 지워지지 않습니다.
              </p>
            )}
            {notice && <p className="notice">{notice}</p>}
          </section>

          {data.demoEnabled && <OperationCard data={data} busy={busy} run={(label, path) => run(label, () => post(path))} />}

          <section>
            <Diagram data={data} rates={rates} />
          </section>

          {data.bulk && <BulkCard bulk={data.bulk} />}

          <PeriodCard data={data} busy={busy} onClose={close} notice={notice?.includes("마감") ? notice : null} />

          <ReconCard
            data={data}
            busy={busy}
            onRun={() => run("대사", () => post("/v1/reconciliations"))}
            onDrift={() => run("집계에 오차 넣기", () => post("/v1/demo/drift"))}
            onUndo={() => run("오차 되돌리기", () => post("/v1/demo/drift/undo"))}
          />

          <section className="card">
            <h2>사용량 집계</h2>
            <div className="stage-body">
              <Num label="성공한 호출" value={data.usage.succeededEvents} />
              <Num label="실패한 호출 (청구 안 함)" value={data.usage.failedEvents} />
              <Num label="청구 대상 토큰" value={data.usage.billableTokens} />
              <Num label="고객 수" value={data.usage.tenantCount} />
              <TopTenants data={data} />
              <UsageTable data={data} />
            </div>
          </section>

          <section className="card">
            <h2>청구서</h2>
            <p className="desc">요청 시각의 단가를 붙여 끝까지 계산한 뒤, 마지막에 한 번만 반올림합니다.</p>
            {data.invoiceCount > data.invoices.length && (
              <p className="muted">전체 {data.invoiceCount.toLocaleString("ko-KR")}장 가운데 {data.invoices.length}장만 보여 줍니다.</p>
            )}
            {data.invoices.length === 0 ? (
              <p className="muted">아직 만든 청구서가 없습니다.</p>
            ) : (
              data.invoices.map((inv) => (
                <InvoiceCard
                  key={inv.invoiceId}
                  invoice={inv}
                  settlement={data.settlements.find((s) => s.invoiceId === inv.invoiceId)}
                  busy={busy}
                  run={run}
                />
              ))
            )}
          </section>

          <PaymentCard
            data={data}
            busy={busy}
            run={run}
            notice={notice && /결제|고객 B|오류 청구/.test(notice) ? notice : null}
          />

          <ReversalCard
            data={data}
            busy={busy}
            run={run}
            notice={notice && /번복|환불|이중|유실/.test(notice) ? notice : null}
          />

          <section className="pending">
            <h2>준비 중 (아직 동작하지 않음)</h2>
            <ul>
              <li>깨진 이벤트 격리: 깨진 이벤트를 따로 빼 두고 뒤의 이벤트를 계속 처리합니다.</li>
              <li>게이트웨이 재시도: 접수 확인을 못 받으면 같은 event_id로 다시 보냅니다.</li>
            </ul>
          </section>
        </>
      )}
    </main>
  );
}

function Num(props: { label: string; value: number; highlight?: boolean }) {
  return (
    <div className={props.highlight ? "num highlight" : "num"}>
      <span className="value">{props.value.toLocaleString("ko-KR")}</span>
      <span className="label">{props.label}</span>
    </div>
  );
}

function PeriodCard(props: { data: Overview; busy: boolean; onClose: (periodId: string) => void; notice: string | null }) {
  const { data } = props;
  const now = Date.now();
  return (
    <section className="card">
      <h2>월 마감</h2>
      <p className="muted">
        청구서는 마감할 때에만 만들어집니다. 큐에 기다리는 건이 없고, 원본과 집계의 사용량이 일치하고, 원본으로 다시 계산한 금액이
        같아야 마감됩니다. 하나라도 걸리면 아무것도 바뀌지 않고 이유가 나옵니다. 마감된 달의 숫자와 청구서는 고치지 않습니다.
      </p>
      {props.notice && <p className="notice">{props.notice}</p>}
      {data.periods.length === 0 ? (
        <p className="muted">아직 사용량이 들어온 달이 없습니다.</p>
      ) : (
        <table>
          <thead>
            <tr>
              <th>청구 월 (UTC)</th>
              <th>상태</th>
              <th className="r">고객 수</th>
              <th className="r">이월되어 들어온 토큰</th>
              <th className="r">청구서</th>
              <th className="r">청구액 합계</th>
              <th></th>
            </tr>
          </thead>
          <tbody>
            {data.periods.map((p) => {
              const inGrace = new Date(p.graceUntil).getTime() > now;
              return (
                <tr key={p.periodId}>
                  <td>{p.periodId}</td>
                  <td className={p.status === "CLOSED" ? "ok-text" : undefined}>
                    {p.status === "CLOSED" ? "마감됨" : inGrace ? "열림 (아직 끝나지 않은 달)" : "열림"}
                  </td>
                  <td className="r">{p.tenants.toLocaleString("ko-KR")}</td>
                  <td className="r">{p.carriedInTokens.toLocaleString("ko-KR")}</td>
                  <td className="r">{p.invoices.toLocaleString("ko-KR")}장</td>
                  <td className="r">{p.invoicedTotal.toLocaleString("ko-KR")}원</td>
                  <td className="r">
                    {p.status === "OPEN" && !inGrace && (
                      <button disabled={props.busy} onClick={() => props.onClose(p.periodId)}>
                        마감하기
                      </button>
                    )}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
    </section>
  );
}

function ReconCard(props: { data: Overview; busy: boolean; onRun: () => void; onDrift: () => void; onUndo: () => void }) {
  const { data } = props;
  const notReady = data.queue.waiting > 0 || data.archive.behind > 0;
  return (
    <section className="card">
      <h2>대사 (원본과 집계 비교)</h2>
      <p className="muted">
        큐를 지나간 이벤트는 워커와 별도로 원본 보관소에 그대로 쌓입니다. 대사는 도착 날짜별로 원본을 event_id당 한 번씩만 세어 더한 값과
        워커가 만든 집계를 비교합니다. 토큰 1개라도 다르면 불일치입니다.
      </p>
      <div className="buttons">
        <button disabled={props.busy || notReady} onClick={props.onRun}>
          대사 실행
        </button>
        {data.demoEnabled && (
          <>
            <button className="warn" disabled={props.busy} onClick={props.onDrift}>
              집계에 토큰 1개 몰래 더하기
            </button>
            <button disabled={props.busy} onClick={props.onUndo}>
              몰래 더한 것 되돌리기
            </button>
          </>
        )}
      </div>
      {notReady && <p className="muted">워커와 원본 보관소가 큐를 끝까지 읽은 뒤에 대사할 수 있습니다.</p>}
      {data.reconciliations.length === 0 ? (
        <p className="muted">아직 대사한 적이 없습니다.</p>
      ) : (
        <table>
          <thead>
            <tr>
              <th>도착 날짜 (UTC)</th>
              <th>결과</th>
              <th className="r">원본 건수</th>
              <th className="r">집계 건수</th>
              <th className="r">원본 토큰</th>
              <th className="r">집계 토큰</th>
            </tr>
          </thead>
          <tbody>
            {data.reconciliations.map((r) => (
              <tr key={r.ingestedDate}>
                <td>{r.ingestedDate}</td>
                <td className={r.status === "MATCHED" ? "ok-text" : "warn-text"}>
                  {r.status === "MATCHED" ? "일치" : `불일치 ${r.diffCount.toLocaleString("ko-KR")}곳`}
                </td>
                <td className="r">{r.archiveEvents.toLocaleString("ko-KR")}</td>
                <td className="r">{r.dbEvents.toLocaleString("ko-KR")}</td>
                <td className="r">{r.archiveTokens.toLocaleString("ko-KR")}</td>
                <td className="r">{r.dbTokens.toLocaleString("ko-KR")}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {data.reconciliations
        .filter((r) => r.status === "MISMATCHED")
        .slice(0, 1)
        .map((r) => (
          <div key={r.ingestedDate}>
            <h4>어긋난 곳 ({r.ingestedDate}, 앞에서 {r.diffs.length}곳)</h4>
            <table>
              <thead>
                <tr>
                  <th>고객</th>
                  <th>요청 시각대</th>
                  <th>모델 · 항목</th>
                  <th className="r">원본</th>
                  <th className="r">집계</th>
                  <th className="r">차이</th>
                </tr>
              </thead>
              <tbody>
                {r.diffs.map((d, i) => (
                  <tr key={i}>
                    <td>{d.tenantId}</td>
                    <td>{d.startedHour.replace("T", " ").slice(0, 16)}</td>
                    <td>
                      {d.model} · {d.metricType === "input_tokens" ? "입력" : "출력"}
                      {d.status === "failed" ? " (실패)" : ""}
                    </td>
                    <td className="r">{d.archiveAmount.toLocaleString("ko-KR")}</td>
                    <td className="r">{d.dbAmount.toLocaleString("ko-KR")}</td>
                    <td className="r warn-text">{(d.dbAmount - d.archiveAmount).toLocaleString("ko-KR")}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ))}
    </section>
  );
}

function BulkCard({ bulk }: { bulk: BulkStatus }) {
  const label = {
    SENDING: "보내는 중",
    CATCHING_UP: "워커가 따라잡는 중",
    DONE: "모두 반영됨",
    TIMED_OUT: "기다리다 멈춤 (15분 안에 모두 반영되지 않음)",
  }[bulk.state];
  const matched = bulk.state === "DONE" && bulk.applied === bulk.accepted && bulk.accepted === bulk.sent;
  const active = bulk.state === "SENDING" || bulk.state === "CATCHING_UP";
  const rate = (count: number, seconds: number | null) =>
    seconds && seconds > 0 ? `${seconds}초 · 초당 ${Math.round(count / seconds).toLocaleString("ko-KR")}건` : "재는 중";
  return (
    <section className="card">
      <h2>대량 전송 결과 <span className={matched ? "badge ok" : "badge"}>{label}</span></h2>
      <div className="stage-body">
        <div className="wide progress">
          <ProgressRow label="보내기" done={bulk.sent} total={bulk.requested} />
          <ProgressRow label="반영" done={bulk.applied} total={Math.max(bulk.accepted, 1)} />
        </div>
        <Num label="보낸 건수" value={bulk.sent} />
        <Num label="접수된 건수" value={bulk.accepted} />
        <Num label="반영된 건수" value={bulk.applied} highlight={bulk.applied < bulk.accepted} />
        <Num label="접수되지 않은 건수" value={bulk.notAccepted} highlight={bulk.notAccepted > 0} />
        <div className="wide facts">
          <span>접수까지: {rate(bulk.accepted, bulk.sendSeconds)}</span>
          <span>보내기 시작부터 모두 반영까지: {rate(bulk.applied, bulk.totalSeconds)} (워커를 멈췄다면 그 시간 포함)</span>
          <span>
            {matched
              ? `보낸 건수와 반영된 건수가 일치합니다${bulk.stoppedEarly ? " (중간에 멈춘 데까지)" : ""}.`
              : bulk.state === "DONE"
                ? "건수가 맞지 않습니다."
                : active
                  ? "끝나면 DB에 기록된 건수를 세어 대조합니다. 그 전의 반영 건수는 큐에 남은 건수로 어림한 값입니다."
                  : "끝나지 않았습니다."}
          </span>
        </div>
        <p className="muted wide">
          값의 출처: {bulk.source ?? "확인 중"}. 가상 고객 1,000곳 가운데 두 곳이 전체의 절반쯤을 씁니다.
        </p>
      </div>
    </section>
  );
}

function ProgressRow(props: { label: string; done: number; total: number }) {
  const pct = Math.min(100, (props.done / props.total) * 100);
  return (
    <div className="top-row">
      <span>{props.label}</span>
      <div className="bar"><div className="bar-fill" style={{ width: `${pct}%` }} /></div>
      <span className="r">{pct.toFixed(0)}%</span>
    </div>
  );
}

function TopTenants({ data }: { data: Overview }) {
  const top = data.usage.topTenants;
  if (top.length === 0 || data.usage.billableTokens === 0) return null;
  return (
    <div className="wide top">
      <h4>토큰을 많이 쓴 고객 (전체 대비)</h4>
      {top.map((t) => {
        const pct = (t.tokens / data.usage.billableTokens) * 100;
        return (
          <div key={t.tenantId} className="top-row">
            <span>{t.tenantId}</span>
            <div className="bar"><div className="bar-fill" style={{ width: `${pct}%` }} /></div>
            <span className="r">{pct.toFixed(1)}%</span>
          </div>
        );
      })}
    </div>
  );
}

function UsageTable({ data }: { data: Overview }) {
  if (data.usage.rows.length === 0) return <p className="muted wide">아직 집계된 사용량이 없습니다.</p>;
  return (
    <table className="wide">
      <thead>
        <tr>
          <th>고객</th>
          <th>요청 시각 (UTC, 시 단위)</th>
          <th>청구 월</th>
          <th>모델</th>
          <th>항목</th>
          <th>상태</th>
          <th className="r">토큰</th>
          <th className="r">건수</th>
        </tr>
      </thead>
      <tbody>
        {data.usage.rows.map((r, i) => (
          <tr key={i} className={r.status === "failed" ? "failed" : undefined}>
            <td>{r.tenantId}</td>
            <td>{r.startedHour}</td>
            <td>{r.periodId}</td>
            <td>{r.model}</td>
            <td>{METRIC[r.metricType] ?? r.metricType}</td>
            <td>{r.status === "failed" ? "실패" : "성공"}</td>
            <td className="r">{r.amount.toLocaleString("ko-KR")}</td>
            <td className="r">{r.eventCount}</td>
          </tr>
        ))}
      </tbody>
      {data.usage.rowCount > data.usage.rows.length && (
        <caption>집계 행 {data.usage.rowCount.toLocaleString("ko-KR")}개 가운데 앞의 {data.usage.rows.length}개</caption>
      )}
    </table>
  );
}

const REFUND_STATUS: Record<string, string> = {
  REQUESTED: "요청함",
  SUCCEEDED: "환불 완료",
  FAILED: "실패, 다시 시도 중",
  NEEDS_ATTENTION: "사람 확인 필요",
};

function SettlementBox(props: {
  s: Settlement;
  busy: boolean;
  run: (label: string, action: () => Promise<unknown>) => void;
}) {
  const { s, busy, run } = props;
  const won = (n: number) => `${n.toLocaleString("ko-KR")}원`;
  const isPaid = s.payment?.status === "PAID";
  return (
    <div className="settlement">
      <div className="rounding">
        <div>
          <span className="label">번복분을 뺀 금액</span>
          <span className="value">{s.adjustedExact}</span>
        </div>
        <span className="arrow-right" aria-hidden="true">
          →
        </span>
        <div>
          <span className="label">맞는 청구액 (다시 한 번 반올림)</span>
          <span className="value big">{won(s.adjustedTotal)}</span>
        </div>
        <div>
          <span className="label">받은 돈</span>
          <span className="value">{isPaid ? won(s.paid) : "아직 결제 전"}</span>
        </div>
        <div>
          <span className="label">돌려준 돈</span>
          <span className="value">
            {won(s.refunded)}
            {s.refundPending > 0 && <span className="warn-text"> (+ 진행 중 {won(s.refundPending)})</span>}
          </span>
        </div>
      </div>
      {s.adjustments.length > 0 && (
        <table>
          <thead>
            <tr>
              <th>번복한 event_id</th>
              <th>사유</th>
              <th className="r">덜어 낸 금액</th>
            </tr>
          </thead>
          <tbody>
            {s.adjustments.map((a) => (
              <tr key={a.adjustmentId}>
                <td>{a.eventId}</td>
                <td>{a.reason}</td>
                <td className="r">- {a.exactAmount}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {s.refunds.length > 0 && (
        <table>
          <thead>
            <tr>
              <th>환불</th>
              <th>상태</th>
              <th className="r">시도</th>
              <th>마지막 오류</th>
              <th className="r">금액</th>
              <th></th>
            </tr>
          </thead>
          <tbody>
            {s.refunds.map((r) => (
              <tr key={r.refundId}>
                <td>#{r.refundId}</td>
                <td className={r.status === "SUCCEEDED" ? "ok-text" : "warn-text"}>{REFUND_STATUS[r.status]}</td>
                <td className="r">{r.attempts}번</td>
                <td>{r.lastError ?? ""}</td>
                <td className="r">{won(r.amount)}</td>
                <td className="r">
                  {r.status === "NEEDS_ATTENTION" && (
                    <button disabled={busy} onClick={() => run("환불 다시 시도", () => post(`/v1/refunds/${r.refundId}/retry`))}>
                      다시 시도
                    </button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}

function gatewayLabel(g: NonNullable<Overview["gateway"]>) {
  if (g.name === "toss") return "토스페이먼츠 테스트 모드 (실제 돈은 움직이지 않음)";
  if (g.name === "fake") {
    return g.tossKeys === "TEST" ? "가짜 (돈이 움직이지 않음)" : "가짜 (돈이 움직이지 않음, 토스 키가 없거나 더미값)";
  }
  return g.name;
}

const PAYMENT_STATUS: Record<string, string> = {
  REQUESTED: "결제창 승인을 기다리는 중",
  CONFIRMING: "결제 회사에 확정을 묻는 중",
  NEEDS_ATTENTION: "받았는지 알 수 없음, 사람 확인 필요",
};

/** 고객별로 받을 돈과 결제. 최소 결제 금액에 못 미치면 다음 달 청구서와 합쳐 받는다. */
function PaymentCard(props: {
  data: Overview;
  busy: boolean;
  run: (label: string, action: () => Promise<unknown>) => void;
  notice: string | null;
}) {
  const { data, busy, run } = props;
  const [wrongTotal, setWrongTotal] = useState(16000);
  const [wrongPart, setWrongPart] = useState(1000);
  const wrongOk = wrongPart >= 1 && wrongTotal - 2 * wrongPart >= 2 && wrongTotal <= 10_000_000;
  const g = data.gateway;
  if (!g) return null;
  const won = (n: number | undefined) => `${(n ?? 0).toLocaleString("ko-KR")}원`;

  const pay = async (tenantId: string) => {
    const checkout = (await post(`/v1/tenants/${tenantId}/checkout`)) as Checkout;
    if (checkout.provider === "toss" && checkout.clientKey) {
      // 결제창이 열린다. 승인하면 이 페이지로 돌아와 확정을 요청한다.
      await openTossPaymentWindow({
        clientKey: checkout.clientKey,
        orderId: checkout.orderId,
        orderName: checkout.orderName,
        amount: checkout.amount,
      });
      return;
    }
    await post("/v1/payments/confirm", {
      orderId: checkout.orderId,
      paymentKey: checkout.autoPaymentKey,
      amount: checkout.amount,
    });
  };

  return (
    <section className="card">
      <h2>
        결제 <span className="badge">결제 회사: {gatewayLabel(g)}</span>
      </h2>
      <p className="muted">
        고객마다 아직 받지 않은 청구서를 모아 한 번에 받습니다. 받을 돈의 합이 최소 결제 금액 {won(g.minimumAmount)}에 못 미치면
        청구서는 그대로 두고, 다음 달 청구서와 합쳐서 받습니다. 결제는 결제할 것을 먼저 적고, 결제창에서 승인한 뒤, 서버가 금액을
        대조하고 확정합니다.
      </p>
      {data.accounts.length === 0 ? (
        <p className="muted">아직 청구서가 없습니다.</p>
      ) : (
        <table>
          <thead>
            <tr>
              <th>고객</th>
              <th>아직 받지 않은 청구서</th>
              <th className="r">받을 돈</th>
              <th>상태</th>
              <th></th>
            </tr>
          </thead>
          <tbody>
            {data.accounts.map((a) => (
              <tr key={a.tenantId}>
                <td>{a.tenantId}</td>
                <td>{a.due.length === 0 ? "없음" : a.due.map((d) => `${d.periodId} ${won(d.amount)}`).join(" + ")}</td>
                <td className="r">{won(a.dueTotal)}</td>
                <td className={a.payable ? "" : "muted"}>
                  {a.openPayment && a.openPayment.status !== "REQUESTED" ? (
                    <span className="warn-text">
                      {PAYMENT_STATUS[a.openPayment.status]} ({won(a.openPayment.amount)}
                      {a.openPayment.lastError ? `, ${a.openPayment.lastError}` : ""})
                    </span>
                  ) : a.payable ? (
                    "결제할 수 있음"
                  ) : (
                    a.notPayableReason
                  )}
                </td>
                <td className="r">
                  {a.payable && (
                    <button disabled={busy} onClick={() => run("결제", () => pay(a.tenantId))}>
                      {won(a.dueTotal)} 결제하기
                    </button>
                  )}
                  {a.openPayment?.status === "NEEDS_ATTENTION" && (
                    <button
                      disabled={busy}
                      onClick={() => run("결제 다시 확인", () => post(`/v1/payments/${a.openPayment!.orderId}/retry`))}
                    >
                      다시 확인
                    </button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {data.demoEnabled && (
        <div className="buttons" style={{ marginTop: 8 }}>
          <button disabled={busy} onClick={() => run("고객 B 이벤트 보내기", () => post("/v1/demo/tenant-b"))}>
            두 번째 고객(tenant_B) 이벤트 5건 보내기
          </button>
          {g.name === "fake" && (
            <button
              className="warn"
              disabled={busy}
              onClick={() => run("결제 응답 유실 예약", () => post("/v1/demo/gateway/lose-next-confirm-response"))}
            >
              다음 결제 확정의 응답을 잃어버리게 하기
            </button>
          )}
        </div>
      )}
      {data.demoEnabled && (
        <div className="buttons" style={{ marginTop: 8, alignItems: "center" }}>
          <span>오류 청구 시연: 청구액</span>
          <input
            type="number"
            min={4}
            step={1000}
            value={wrongTotal}
            onChange={(e) => setWrongTotal(Math.floor(Number(e.target.value)))}
            style={{ width: 90 }}
          />
          <span>원 가운데 잘못 청구된</span>
          <input
            type="number"
            min={1}
            step={100}
            value={wrongPart}
            onChange={(e) => setWrongPart(Math.floor(Number(e.target.value)))}
            style={{ width: 80 }}
          />
          <span>원</span>
          <button
            disabled={busy || !wrongOk}
            onClick={() =>
              run("오류 청구 이벤트 보내기", () => post(`/v1/demo/wrong-charge?total=${wrongTotal}&wrong=${wrongPart}`))
            }
          >
            세 번째 고객(tenant_C) 이벤트 4건 보내기
          </button>
        </div>
      )}
      {data.demoEnabled && (
        <p className="muted">
          tenant_C의 1월 호출 세 건에 마지막 호출이 다른 event_id로 한 번 더 들어옵니다. 1월을 마감하면 청구액이{" "}
          {wrongOk ? wrongTotal.toLocaleString("ko-KR") : "?"}원이 되고, 결제한 뒤 evt_c_{wrongTotal}_{wrongPart}_3_again을
          번복하면 {wrongOk ? wrongPart.toLocaleString("ko-KR") : "?"}원이 환불되어 맞는 금액{" "}
          {wrongOk ? (wrongTotal - wrongPart).toLocaleString("ko-KR") : "?"}원이 남습니다. 금액은 써넣는 것이 아니라 그만큼의
          토큰을 보내서 만듭니다.
        </p>
      )}
      {data.demoEnabled && (
        <p className="muted">
          tenant_B는 1월 64원, 2월 94원이라 한 달씩은 최소 금액에 못 미치고, 두 달을 마감하면 158원을 한 번에 받습니다. 2월의
          evt_b_4_again은 같은 호출이 두 번 청구된 것이라, 결제 뒤에 번복하면 8원이 환불됩니다.
        </p>
      )}
      {props.notice && <p className="notice">{props.notice}</p>}
      {g.paymentsNeedingAttention > 0 && (
        <p className="warn-text">받았는지 사람이 확인해야 하는 결제가 {g.paymentsNeedingAttention}건 있습니다.</p>
      )}
    </section>
  );
}

function ReversalCard(props: {
  data: Overview;
  busy: boolean;
  run: (label: string, action: () => Promise<unknown>) => void;
  notice: string | null;
}) {
  const { data, busy, run } = props;
  const [eventId, setEventId] = useState("evt_answer_4_again");
  const [reason, setReason] = useState("같은 호출이 두 번 청구됨");
  const g = data.gateway;
  return (
    <section className="card">
      <h2>
        번복과 환불 {g && <span className="badge">결제 회사: {gatewayLabel(g)}</span>}
      </h2>
      <p className="muted">
        마감한 뒤에 더 청구한 것이 드러나면 청구서와 집계는 그대로 두고 차감 기록을 덧붙입니다. 이미 받은 돈이 다시 계산한 청구액보다
        많으면 그 차이를 바로 환불합니다. 환불은 먼저 적어 두고 결제 회사를 부른 뒤 결과를 적으며, 같은 키로 다시 불러도 한 번만
        환불됩니다.
      </p>
      <div className="buttons">
        <input value={eventId} onChange={(e) => setEventId(e.target.value)} placeholder="event_id" aria-label="번복할 event_id" />
        <input value={reason} onChange={(e) => setReason(e.target.value)} placeholder="사유" aria-label="번복 사유" />
        <button
          disabled={busy || eventId.trim() === ""}
          onClick={() => run("번복", () => post("/v1/reversals", { event_id: eventId.trim(), reason }))}
        >
          이 호출을 번복하기
        </button>
      </div>
      {data.demoEnabled && g?.name === "fake" && (
        <div className="buttons" style={{ marginTop: 8 }}>
          <button className="warn" disabled={busy} onClick={() => run("이중 청구 보내기", () => post("/v1/demo/double-charge"))}>
            4번 호출을 다른 event_id로 한 번 더 보내기
          </button>
          <button
            className="warn"
            disabled={busy}
            onClick={() =>
              run("환불 장애", () => post(`/v1/demo/gateway/refund-failure/${g.failingRefunds ? "off" : "on"}`))
            }
          >
            {g.failingRefunds ? "결제 회사 환불 장애 끄기" : "결제 회사 환불 장애 켜기"}
          </button>
          <button
            className="warn"
            disabled={busy}
            onClick={() => run("응답 유실 예약", () => post("/v1/demo/gateway/lose-next-refund-response"))}
          >
            다음 환불의 응답을 잃어버리게 하기
          </button>
        </div>
      )}
      {props.notice && <p className="notice">{props.notice}</p>}
      {g && g.charged !== null && (
        <p className="muted">
          결제 회사 쪽 장부: 받은 돈 {g.charged.toLocaleString("ko-KR")}원, 돌려준 돈 {(g.refunded ?? 0).toLocaleString("ko-KR")}원.{" "}
          {g.failingRefunds && <span className="warn-text">지금 환불 요청을 거절하는 중입니다. </span>}
          {g.refundsNeedingAttention > 0 && (
            <span className="warn-text">사람이 확인해야 하는 환불이 {g.refundsNeedingAttention}건 있습니다.</span>
          )}
        </p>
      )}
    </section>
  );
}

function InvoiceCard({
  invoice,
  settlement,
  busy,
  run,
}: {
  invoice: Invoice;
  settlement?: Settlement;
  busy: boolean;
  run: (label: string, action: () => Promise<unknown>) => void;
}) {
  return (
    <div className="invoice wide">
      <h4>
        {invoice.tenantId} · {invoice.periodId} 청구서{" "}
        {invoice.reconciliationStatus === "MATCHED" && <span className="badge ok">대사 통과</span>}
      </h4>
      <table>
        <thead>
          <tr>
            <th>모델</th>
            <th>항목</th>
            <th>단가 적용 시작 (UTC)</th>
            <th className="r">토큰</th>
            <th className="r">단가</th>
            <th className="r">금액</th>
          </tr>
        </thead>
        <tbody>
          {invoice.lines.map((l, i) => (
            <tr key={i}>
              <td>
                {l.model}
                {l.usagePeriodId !== invoice.periodId && <span className="badge"> {l.usagePeriodId} 사용분 이월</span>}
              </td>
              <td>{METRIC[l.metricType] ?? l.metricType}</td>
              <td>{l.priceFrom}</td>
              <td className="r">{l.quantity.toLocaleString("ko-KR")}</td>
              <td className="r">× {l.unitPrice}</td>
              <td className="r">{l.amount}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <div className="rounding">
        <div>
          <span className="label">반올림 전 합계</span>
          <span className="value">{invoice.exactAmount}</span>
        </div>
        <span className="arrow-right" aria-hidden="true">
          →
        </span>
        <div>
          <span className="label">청구액 (마지막에 한 번 반올림)</span>
          <span className="value big">{invoice.totalAmount.toLocaleString("ko-KR")}원</span>
        </div>
        <div>
          <span className="label">대사</span>
          <span className="value small">
            {invoice.reconciliationStatus === "MATCHED" ? "통과" : "마감 전에 만든 청구서"}
          </span>
        </div>
      </div>
      {settlement && <SettlementBox s={settlement} busy={busy} run={run} />}
    </div>
  );
}
