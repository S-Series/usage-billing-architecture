import { useCallback, useEffect, useState, type ReactNode } from "react";
import { getOverview, post, type Invoice, type Overview } from "./api";

const TENANT = "tenant_A";
const METRIC: Record<string, string> = { input_tokens: "입력 토큰", output_tokens: "출력 토큰" };

export default function App() {
  const [data, setData] = useState<Overview | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const refresh = useCallback(async () => {
    try {
      setData(await getOverview());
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
                      워커 멈추기
                    </button>
                  ) : (
                    <button disabled={busy} onClick={() => run("워커 재개", () => post("/v1/demo/worker/start"))}>
                      워커 다시 켜기
                    </button>
                  ))}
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

          <section className="flow">
            <Stage title="수집 서버" desc="이벤트를 큐에 넣고, 큐가 받았다고 확인하면 접수 확인을 돌려줍니다.">
              <Num label="큐에 접수된 건수" value={data.queue.accepted} />
            </Stage>
            <Arrow />
            <Stage title="큐 (Kafka)" desc="event_id로 구역을 나눕니다. 워커가 느리거나 멈춰도 여기서 기다립니다.">
              <Num label="기다리는 건수" value={data.queue.waiting} highlight={data.queue.waiting > 0} />
              <div className="partitions">
                {data.queue.partitions.map((p) => (
                  <div key={p.partition} className="partition">
                    <span>구역 {p.partition}</span>
                    <Bar done={p.bookmark} total={p.endOffset} />
                    <span className="muted">
                      책갈피 {p.bookmark} / 끝 {p.endOffset}
                    </span>
                  </div>
                ))}
              </div>
            </Stage>
            <Arrow />
            <Stage
              title="워커"
              desc="묶음의 합계와 책갈피를 한 트랜잭션으로 저장합니다. 같은 event_id는 한 번만 반영합니다."
              badge={
                data.worker.present ? (
                  <span className={data.worker.running ? "badge ok" : "badge stop"}>
                    {data.worker.running ? "동작 중" : "멈춤"}
                  </span>
                ) : (
                  <span className="badge">이 서버에서는 꺼짐</span>
                )
              }
            >
              <Num label="읽고 지나간 건수" value={data.queue.consumed} />
              <Num label="반영한 건수" value={data.worker.distinctEvents} />
              <Num label="중복으로 걸러진 건수" value={data.worker.duplicatesDropped} />
            </Stage>
            <Arrow />
            <Stage title="사용량 집계 (PostgreSQL)" desc="사용량만 셉니다. 단가는 아직 붙지 않습니다.">
              <Num label="성공한 호출" value={data.usage.succeededEvents} />
              <Num label="실패한 호출 (청구 안 함)" value={data.usage.failedEvents} />
              <Num label="청구 대상 토큰" value={data.usage.billableTokens} />
              <UsageTable data={data} />
            </Stage>
            <Arrow />
            <Stage title="청구서" desc="요청 시각의 단가를 붙여 끝까지 계산한 뒤, 마지막에 한 번만 반올림합니다.">
              {data.invoices.length === 0 ? (
                <p className="muted">아직 만든 청구서가 없습니다.</p>
              ) : (
                data.invoices.map((inv) => <InvoiceCard key={inv.invoiceId} invoice={inv} />)
              )}
            </Stage>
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

function Stage(props: { title: string; desc: string; badge?: ReactNode; children: ReactNode }) {
  return (
    <div className="stage">
      <div className="stage-head">
        <h3>{props.title}</h3>
        {props.badge}
      </div>
      <p className="desc">{props.desc}</p>
      <div className="stage-body">{props.children}</div>
    </div>
  );
}

function Arrow() {
  return (
    <div className="arrow" aria-hidden="true">
      ↓
    </div>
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

function Bar(props: { done: number; total: number }) {
  const pct = props.total === 0 ? 100 : Math.round((props.done / props.total) * 100);
  return (
    <div className="bar">
      <div className="bar-fill" style={{ width: `${pct}%` }} />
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
