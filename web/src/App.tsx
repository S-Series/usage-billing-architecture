import { useCallback, useEffect, useRef, useState } from "react";
import { getOverview, post, type BulkStatus, type Invoice, type Overview } from "./api";
import Diagram, { type Rates } from "./Diagram";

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

  const issue = (periodId: string) =>
    run(`${periodId} 청구서 만들기`, () => post("/v1/invoices", { tenant_id: TENANT, period_id: periodId }));

  return (
    <main>
      <header>
        <h1>사용량 과금 흐름</h1>
        <p className="sub">
          화면의 숫자는 모두 서버가 큐와 DB에서 지금 읽은 값입니다. 1초마다 새로 읽습니다.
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
                {data.bulk && (data.bulk.state === "DONE" || data.bulk.state === "TIMED_OUT") && data.queue.waiting === 0 && (
                  <button
                    className="warn"
                    disabled={busy}
                    onClick={() => {
                      if (window.confirm("대량 전송으로 생긴 가상 고객의 기록을 지웁니다. 정답표의 고객과 청구서는 그대로 둡니다. 지울까요?")) {
                        run("대량 전송 기록 지우기", () => post("/v1/demo/bulk/clear"));
                      }
                    }}
                  >
                    대량 전송 기록 지우기
                  </button>
                )}
                <button disabled={busy || data.queue.waiting > 0} onClick={() => issue("2026-01")}>
                  1월 청구서 만들기
                </button>
                <button disabled={busy || data.queue.waiting > 0} onClick={() => issue("2026-02")}>
                  2월 청구서 만들기
                </button>
              </div>
            ) : (
              <p className="muted">시연 조작은 서버를 APP_DEMO_ENABLED=true 로 띄웠을 때만 켜집니다.</p>
            )}
            {data.demoEnabled && data.queue.waiting > 0 && (
              <p className="muted">큐에서 기다리는 건이 있는 동안에는 청구서를 만들 수 없습니다. 한 번 만든 청구서는 고치지 않기 때문입니다.</p>
            )}
            {notice && <p className="notice">{notice}</p>}
          </section>

          <section>
            <Diagram data={data} rates={rates} />
          </section>

          {data.bulk && <BulkCard bulk={data.bulk} />}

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
            {data.invoices.length === 0 ? (
              <p className="muted">아직 만든 청구서가 없습니다.</p>
            ) : (
              data.invoices.map((inv) => <InvoiceCard key={inv.invoiceId} invoice={inv} />)
            )}
          </section>

          <section className="pending">
            <h2>준비 중 (아직 동작하지 않음)</h2>
            <ul>
              <li>원본 보관과 대사: 원본과 집계를 대조해 어긋나면 청구서 발행을 막습니다.</li>
              <li>깨진 이벤트 격리: 깨진 이벤트를 따로 빼 두고 뒤의 이벤트를 계속 처리합니다.</li>
              <li>월 마감, 이월, 번복: 마감한 달은 고치지 않고 차감 기록을 덧붙입니다.</li>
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

function InvoiceCard({ invoice }: { invoice: Invoice }) {
  return (
    <div className="invoice wide">
      <h4>
        {invoice.tenantId} · {invoice.periodId} 청구서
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
              <td>{l.model}</td>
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
            {invoice.reconciliationStatus === "NOT_CHECKED" ? "확인 안 함 (준비 중)" : invoice.reconciliationStatus}
          </span>
        </div>
      </div>
    </div>
  );
}
