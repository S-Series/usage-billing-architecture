import { useCallback, useEffect, useState } from "react";
import { accessHeaders, api, customerEntry, enterAsCustomer, post, type Account, type Checkout, type Invoice, type Settlement } from "./api";
import { Link } from "./router";
import { everyWhileWatching } from "./watching";
import { openTossPaymentWindow, takeTossReturn } from "./toss";

type OpenMonth = {
  periodId: string;
  lines: { model: string; metricType: string; quantity: number; unitPrice: number; estimated: number }[];
  days: { date: string; inputTokens: number; outputTokens: number; estimated: number }[];
  estimatedExact: number;
  estimatedTotal: number;
  failedTokens: number;
  carriedInTokens: number;
  unpricedTokens: number;
};
type PortalData = {
  tenantId: string;
  name: string;
  openMonths: OpenMonth[];
  invoices: { invoice: Invoice; settlement: Settlement; details: Detail[] }[];
  account: Account;
};
type Detail = {
  date: string;
  usagePeriodId: string;
  model: string;
  metricType: string;
  quantity: number;
  unitPrice: number;
  amount: number;
};
const FIRST_ROWS = 12;
type TenantRow = { tenantId: string; name: string; invoices: number };

const METRIC: Record<string, string> = { input_tokens: "입력 토큰", output_tokens: "출력 토큰" };
const REFUND: Record<string, string> = { REQUESTED: "환불 요청함", SUCCEEDED: "환불 완료", FAILED: "다시 시도 중", NEEDS_ATTENTION: "확인 중" };
const n = (v: number) => v.toLocaleString("ko-KR");
const won = (v: number) => `${Math.round(v).toLocaleString("ko-KR")}원`;
const month = (id: string) => `${id.slice(0, 4)}년 ${Number(id.slice(5))}월`;

/** 입력과 출력을 글자와 색으로 함께 구분하는 꼬리표. 색은 styles.css 의 --metric-in, --metric-out 두 곳에서 바꾼다. */
function MetricTag({ type }: { type: string }) {
  const kind = type === "input_tokens" ? "in" : type === "output_tokens" ? "out" : "";
  return <span className={`metric-tag ${kind}`}>{METRIC[type] ?? type}</span>;
}

async function get<T>(path: string): Promise<T> {
  const res = await fetch(api(path), { headers: accessHeaders() });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error((body as { error?: string }).error ?? `서버 응답 ${res.status}`);
  return body as T;
}

function DemoBanner() {
  return (
    <p className="portal-demo">
      <strong>체험용 입장입니다.</strong> 진짜 로그인 대신 고객을 골라 들어갑니다. 들어간 뒤에는 그 고객의 것만 볼 수 있고, 주소의 고객 ID를
      바꿔도 서버가 거절합니다.
    </p>
  );
}

/** 고객 고르기. 로그인을 대신하는 시연용 입구다. */
export function PortalIndex() {
  const [rows, setRows] = useState<TenantRow[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    get<TenantRow[]>("/v1/portal/tenants").then(setRows, (e) => setError(e instanceof Error ? e.message : String(e)));
  }, []);
  const enter = async (tenantId: string) => {
    try {
      await enterAsCustomer(tenantId);
      window.location.hash = `/portal/${tenantId}`;
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  };
  return (
    <>
      <header>
        <h1>고객 화면</h1>
        <p className="sub">고객이 자기 사용량과 요금, 청구서, 결제, 환불을 보는 화면입니다.</p>
      </header>
      <DemoBanner />
      {error && <p className="alert">고객 목록을 읽지 못했습니다 ({error}).</p>}
      {rows && rows.length === 0 && (
        <p className="muted">
          아직 고객이 없습니다. <Link to="/live">운영 화면</Link>에서 사용량을 먼저 보내 보세요.
        </p>
      )}
      {rows && rows.length > 0 && (
        <div className="portal-tenants">
          {rows.map((t) => (
            <button key={t.tenantId} className="portal-tenant" onClick={() => enter(t.tenantId)}>
              <strong>{t.name}</strong>
              <span>{t.tenantId}</span>
              <em>{t.invoices > 0 ? `청구서 ${n(t.invoices)}장` : "청구서 없음"} · 입장</em>
            </button>
          ))}
        </div>
      )}
    </>
  );
}

export function PortalPage({ tenantId }: { tenantId: string }) {
  const [data, setData] = useState<PortalData | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);
  const [opened, setOpened] = useState<number | null>(null);
  const [model, setModel] = useState<string | null>(null);
  const [allRows, setAllRows] = useState(false);
  const [openUsage, setOpenUsage] = useState<string | null>(null);

  const refresh = useCallback(
    () =>
      get<PortalData>(`/v1/portal/${encodeURIComponent(tenantId)}`).then(
        (d) => {
          setData(d);
          setError(null);
        },
        (e) => setError(e instanceof Error ? e.message : String(e)),
      ),
    [tenantId],
  );

  useEffect(() => {
    setData(null);
    refresh();
    return everyWhileWatching(refresh, 3000);
  }, [refresh]);

  // 결제창에서 돌아왔으면 서버에 결제 확정을 요청한다.
  useEffect(() => {
    const back = takeTossReturn();
    if (!back) return;
    if (back.kind === "success") {
      setBusy(true);
      post("/v1/payments/confirm", { orderId: back.orderId, paymentKey: back.paymentKey, amount: back.amount })
        .then(
          () => setNotice("결제가 완료됐습니다."),
          (e) => setNotice(`결제를 확정하지 못했습니다: ${e instanceof Error ? e.message : String(e)}`),
        )
        .finally(() => {
          setBusy(false);
          refresh();
        });
    } else {
      const report = back.orderId ? post("/v1/payments/fail", { orderId: back.orderId, code: back.code, message: back.message }) : Promise.resolve();
      report.finally(() => {
        setNotice(`결제가 승인되지 않았습니다 (${back.code} ${back.message}). 돈은 빠져나가지 않았습니다.`);
        refresh();
      });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const pay = async () => {
    setBusy(true);
    setNotice(null);
    try {
      const checkout = (await post(`/v1/tenants/${encodeURIComponent(tenantId)}/checkout`)) as Checkout;
      if (checkout.provider === "toss" && checkout.clientKey) {
        await openTossPaymentWindow(
          { clientKey: checkout.clientKey, orderId: checkout.orderId, orderName: checkout.orderName, amount: checkout.amount },
          `/portal/${tenantId}`,
        );
        return;
      }
      await post("/v1/payments/confirm", { orderId: checkout.orderId, paymentKey: checkout.autoPaymentKey, amount: checkout.amount });
      setNotice("결제가 완료됐습니다.");
    } catch (e) {
      setNotice(`결제를 시작하지 못했습니다: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setBusy(false);
      refresh();
    }
  };

  if (error && !data) {
    return (
      <>
        <header>
          <h1>고객 화면</h1>
        </header>
        <p className="alert">볼 수 없습니다: {error}</p>
        <p className="portal-refused">
          {customerEntry() && customerEntry()!.tenantId !== tenantId
            ? `지금은 ${customerEntry()!.tenantId}(으)로 입장해 있습니다. 다른 고객의 화면은 서버가 내주지 않습니다.`
            : "이 고객으로 입장하지 않았습니다."}
        </p>
        <p className="buttons">
          <button
            onClick={async () => {
              await enterAsCustomer(tenantId).catch(() => undefined);
              refresh();
            }}
          >
            {tenantId}(으)로 입장하기
          </button>
          <Link to="/portal">고객 고르기로</Link>
        </p>
      </>
    );
  }
  if (!data) return <p className="muted">읽는 중…</p>;

  const a = data.account;
  const refunds = data.invoices.flatMap((v) => v.settlement.refunds.map((r) => ({ ...r, periodId: v.invoice.periodId })));
  const current = data.openMonths[0];

  return (
    <div className="portal">
      <header className="portal-head">
        <div>
          <p className="portal-who">{data.tenantId}</p>
          <h1>{data.name}</h1>
        </div>
        <Link to="/portal" className="portal-switch">
          다른 고객으로 보기
        </Link>
      </header>
      <DemoBanner />
      {notice && <p className="portal-notice">{notice}</p>}

      <div className="portal-split">
      <aside className="portal-top">
        <section className="card portal-estimate">
          <p className="portal-label">{current ? `${month(current.periodId)} 예상 요금` : "이번 달 예상 요금"}</p>
          <p className="portal-big">{current ? won(current.estimatedTotal) : "0원"}</p>
          <p className="portal-caveat">
            확정 금액이 아닙니다. 지금까지 집계된 사용량에 단가를 곱한 값이고, 월 마감 때 원본과 맞춰 본 뒤 청구서로 확정됩니다.
          </p>
        </section>
        <section className="card portal-due">
          <p className="portal-label">지금 내실 금액</p>
          <p className="portal-big">{won(a.dueTotal)}</p>
          {a.due.length > 0 && <p className="portal-caveat">{a.due.map((d) => `${month(d.periodId)} ${won(d.amount)}`).join(" + ")}</p>}
          {a.payable ? (
            <button className="pill solid" disabled={busy} onClick={pay}>
              {won(a.dueTotal)} 결제하기
            </button>
          ) : (
            <p className="portal-caveat">{a.dueTotal > 0 ? a.notPayableReason : "내실 금액이 없습니다."}</p>
          )}
          <p className="portal-tiny">결제는 토스페이먼츠 테스트 모드입니다. 실제 돈은 움직이지 않습니다.</p>
        </section>
      </aside>
      <div className="portal-main">
      <section className="card">
        <h2>아직 청구되지 않은 사용량</h2>
        {data.openMonths.length === 0 && <p className="muted">마감하지 않은 달에 쌓인 사용량이 없습니다.</p>}
        {data.openMonths.map((m) => (
          <div key={m.periodId} className="portal-invoice">
            <button className="portal-invoice-row" onClick={() => setOpenUsage(openUsage === m.periodId ? null : m.periodId)}>
              <strong>{month(m.periodId)}</strong>
              <span className="state">{n(m.lines.reduce((s, l) => s + l.quantity, 0))} 토큰</span>
              <em>예상 {won(m.estimatedTotal)}</em>
              <i>{openUsage === m.periodId ? "접기" : "내역"}</i>
            </button>
            {openUsage === m.periodId && (
              <div className="portal-invoice-body">
                <h3 className="portal-sub">날짜별</h3>
                <table>
                  <thead>
                    <tr>
                      <th>쓴 날 (UTC)</th>
                      <th className="r"><MetricTag type="input_tokens" /></th>
                      <th className="r"><MetricTag type="output_tokens" /></th>
                      <th className="r">예상 금액</th>
                    </tr>
                  </thead>
                  <tbody>
                    {m.days.map((d) => (
                      <tr key={d.date}>
                        <td>{d.date}</td>
                        <td className="r">{n(d.inputTokens)}</td>
                        <td className="r">{n(d.outputTokens)}</td>
                        <td className="r">{d.estimated.toLocaleString("ko-KR", { maximumFractionDigits: 2 })}원</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
                <h3 className="portal-sub">모델별</h3>
                <table>
                  <thead>
                    <tr>
                      <th>모델</th>
                      <th>항목</th>
                      <th className="r">사용량</th>
                      <th className="r">단가</th>
                      <th className="r">예상 금액</th>
                    </tr>
                  </thead>
                  <tbody>
                    {m.lines.map((l) => (
                      <tr key={`${l.model}-${l.metricType}-${l.unitPrice}`}>
                        <td>{l.model}</td>
                        <td><MetricTag type={l.metricType} /></td>
                        <td className="r">{n(l.quantity)}</td>
                        <td className="r">{l.unitPrice}원</td>
                        <td className="r">{l.estimated.toLocaleString("ko-KR", { maximumFractionDigits: 2 })}원</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
                <p className="portal-caveat">
                  {m.carriedInTokens > 0 && `앞선 달에 쓰고 마감 뒤에 도착해 이 달로 넘어온 사용량 ${n(m.carriedInTokens)} 토큰이 들어 있습니다. `}
                  {m.failedTokens > 0 && `실패한 호출 ${n(m.failedTokens)} 토큰은 청구하지 않습니다. `}
                  {m.unpricedTokens > 0 && `단가를 찾지 못한 ${n(m.unpricedTokens)} 토큰은 예상 금액에서 빠져 있습니다.`}
                </p>
              </div>
            )}
          </div>
        ))}
      </section>

      <section className="card">
        <h2>청구서</h2>
        {data.invoices.length === 0 && <p className="muted">아직 발행된 청구서가 없습니다.</p>}
        {data.invoices.map(({ invoice, settlement: s, details }) => {
          const models = [...new Set(details.map((d) => d.model))].sort();
          const picked = model && models.includes(model) ? model : null;
          const rows = picked ? details.filter((d) => d.model === picked) : details;
          const shown = allRows ? rows : rows.slice(0, FIRST_ROWS);
          // 줄마다 반올림하지 않고, 반올림 전 값을 그대로 더한다.
          const subtotal = rows.reduce((sum, d) => sum + d.amount, 0);
          const carried = rows.some((d) => d.usagePeriodId !== invoice.periodId);
          const paid = s.payment?.status === "PAID";
          const isOpen = opened === invoice.invoiceId;
          return (
            <div key={invoice.invoiceId} className="portal-invoice">
              <button className="portal-invoice-row" onClick={() => {
                  setOpened(isOpen ? null : invoice.invoiceId);
                  setModel(null);
                  setAllRows(false);
                }}
              >
                <strong>{month(invoice.periodId)}</strong>
                <span className={paid ? "state paid" : "state"}>{paid ? "결제 완료" : s.adjustedTotal > 0 ? "결제 전" : "낼 금액 없음"}</span>
                {s.refunded > 0 && <span className="state refund">환불 {won(s.refunded)}</span>}
                <em>{won(s.adjustedTotal)}</em>
                <i>{isOpen ? "접기" : "내역"}</i>
              </button>
              {isOpen && (
                <div className="portal-invoice-body">
                  <div className="portal-cats">
                    <button className={picked === null ? "on" : undefined} onClick={() => { setModel(null); setAllRows(false); }}>
                      ALL
                    </button>
                    {models.map((m) => (
                      <button key={m} className={picked === m ? "on" : undefined} onClick={() => { setModel(m); setAllRows(false); }}>
                        {m}
                      </button>
                    ))}
                  </div>
                  <table>
                    <thead>
                      <tr>
                        <th>쓴 날 (UTC)</th>
                        <th>모델</th>
                        <th>항목</th>
                        <th className="r">사용량</th>
                        <th className="r">단가</th>
                        <th className="r">금액</th>
                      </tr>
                    </thead>
                    <tbody>
                      {shown.map((d) => (
                        <tr key={`${d.date}-${d.usagePeriodId}-${d.model}-${d.metricType}-${d.unitPrice}`}>
                          <td>
                            {d.date}
                            {d.usagePeriodId !== invoice.periodId && <span className="portal-carried">지난달에서 넘어옴</span>}
                            {d.date.slice(0, 7) !== d.usagePeriodId && (
                              <span className="portal-carried ended">{Number(d.usagePeriodId.slice(5))}월에 끝난 호출</span>
                            )}
                          </td>
                          <td>{d.model}</td>
                          <td><MetricTag type={d.metricType} /></td>
                          <td className="r">{n(d.quantity)}</td>
                          <td className="r">{d.unitPrice}원</td>
                          <td className="r">{d.amount.toLocaleString("ko-KR", { maximumFractionDigits: 4 })}원</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                  {rows.length > FIRST_ROWS && (
                    <button className="portal-more" onClick={() => setAllRows(!allRows)}>
                      {allRows ? "접기" : `나머지 ${n(rows.length - FIRST_ROWS)}줄 더 보기`}
                    </button>
                  )}
                  <p className="portal-subtotal">
                    <span>{picked ? `${picked} 소계` : "전체 합계"} · {n(rows.length)}줄 · 반올림 전</span>
                    <strong>{subtotal.toLocaleString("ko-KR", { maximumFractionDigits: 4 })}원</strong>
                  </p>
                  {rows.some((d) => d.date.slice(0, 7) !== d.usagePeriodId) && (
                    <p className="portal-caveat">날짜는 호출을 시작한 날이고, 어느 달 사용량인지는 호출이 끝난 때로 정합니다. 달이 바뀔 때 걸친 호출에는 끝난 달을 표시했습니다.</p>
                  )}
                  {carried && (
                    <p className="portal-caveat">"지난달에서 넘어옴"은 앞선 달에 썼지만 그 달 마감 뒤에 도착해 이 청구서에 실린 사용량입니다.</p>
                  )}
                  <p className="portal-sub">청구서 총액</p>
                  <dl className="portal-sums">
                    <div>
                      <dt>청구한 금액</dt>
                      <dd>{won(s.invoicedTotal)}</dd>
                    </div>
                    {s.adjustments.length > 0 && (
                      <div>
                        <dt>잘못 청구되어 뺀 금액 ({s.adjustments.length}건)</dt>
                        <dd>-{won(s.invoicedTotal - s.adjustedTotal)}</dd>
                      </div>
                    )}
                    <div>
                      <dt>내야 맞는 금액</dt>
                      <dd>{won(s.adjustedTotal)}</dd>
                    </div>
                    <div>
                      <dt>낸 금액</dt>
                      <dd>{won(s.paid)}</dd>
                    </div>
                    {(s.refunded > 0 || s.refundPending > 0) && (
                      <div>
                        <dt>돌려받은 금액{s.refundPending > 0 ? ` (처리 중 ${won(s.refundPending)})` : ""}</dt>
                        <dd>{won(s.refunded)}</dd>
                      </div>
                    )}
                  </dl>
                </div>
              )}
            </div>
          );
        })}
      </section>

      <section className="card">
        <h2>환불 내역</h2>
        {refunds.length === 0 ? (
          <p className="muted">환불 내역이 없습니다. 잘못 청구된 것이 확인되면 요청하지 않아도 바로 환불됩니다.</p>
        ) : (
          <table>
            <thead>
              <tr>
                <th>청구서</th>
                <th>상태</th>
                <th className="r">금액</th>
              </tr>
            </thead>
            <tbody>
              {refunds.map((r) => (
                <tr key={r.refundId}>
                  <td>{month(r.periodId)}</td>
                  <td>{REFUND[r.status] ?? r.status}</td>
                  <td className="r">{won(r.amount)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
      </div>
      </div>
    </div>
  );
}
