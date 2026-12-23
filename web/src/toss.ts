// 토스페이먼츠 결제창. 브라우저는 공개 키(클라이언트 키)로 결제창만 열고, 결제 확정은 서버가 한다.
// 고객이 결제창에서 승인하면 토스가 successUrl로 돌려보내며 paymentKey, orderId, amount를 붙여 준다.

type TossPaymentsFactory = ((clientKey: string) => {
  payment(options: { customerKey: string }): {
    requestPayment(request: Record<string, unknown>): Promise<void>;
  };
}) & { ANONYMOUS: string };

declare global {
  interface Window {
    TossPayments?: TossPaymentsFactory;
  }
}

const SDK_URL = "https://js.tosspayments.com/v2/standard";

function loadSdk(): Promise<TossPaymentsFactory> {
  if (window.TossPayments) return Promise.resolve(window.TossPayments);
  return new Promise((resolve, reject) => {
    const script = document.createElement("script");
    script.src = SDK_URL;
    script.onload = () =>
      window.TossPayments ? resolve(window.TossPayments) : reject(new Error("토스 결제창 SDK를 불러오지 못했습니다"));
    script.onerror = () => reject(new Error("토스 결제창 SDK를 불러오지 못했습니다"));
    document.head.appendChild(script);
  });
}

export async function openTossPaymentWindow(checkout: {
  clientKey: string;
  orderId: string;
  orderName: string;
  amount: number;
}, returnTo = "/live"): Promise<void> {
  // 결제창에서 돌아온 뒤 어느 화면으로 갈지 적어 둔다. 주소에는 # 뒤가 붙어 오지 않는다.
  window.sessionStorage.setItem(RETURN_TO, returnTo);
  const TossPayments = await loadSdk();
  const payment = TossPayments(checkout.clientKey).payment({ customerKey: TossPayments.ANONYMOUS });
  const here = window.location.origin + window.location.pathname;
  // 결제 결과는 이 페이지로 돌아오며 주소에 붙어 온다.
  await payment.requestPayment({
    method: "CARD",
    amount: { currency: "KRW", value: checkout.amount },
    orderId: checkout.orderId,
    orderName: checkout.orderName,
    successUrl: `${here}?toss=success`,
    failUrl: `${here}?toss=fail`,
  });
}

export type TossReturn =
  | { kind: "success"; orderId: string; paymentKey: string; amount: number }
  | { kind: "fail"; orderId: string | null; code: string; message: string };

const RETURN_TO = "toss-return-to";

/** 결제창에서 돌아왔을 때 보여 줄 화면. 결제를 시작한 화면이다. */
export function tossReturnPath(): string {
  const saved = window.sessionStorage.getItem(RETURN_TO);
  return saved && saved.startsWith("/") ? saved : "/live";
}

let consumed = false;

/** 결제창에서 돌아온 주소를 한 번만 읽고, 새로 고침해도 다시 처리하지 않게 주소에서 지운다. */
export function takeTossReturn(): TossReturn | null {
  if (consumed) return null;
  const q = new URLSearchParams(window.location.search);
  const kind = q.get("toss");
  if (kind !== "success" && kind !== "fail") return null;
  consumed = true;
  window.history.replaceState(null, "", window.location.pathname + "#" + tossReturnPath());
  if (kind === "success") {
    const orderId = q.get("orderId");
    const paymentKey = q.get("paymentKey");
    const amount = Number(q.get("amount"));
    if (!orderId || !paymentKey || !Number.isFinite(amount)) {
      return { kind: "fail", orderId, code: "INVALID_RETURN", message: "결제창에서 돌아온 값이 모자랍니다" };
    }
    return { kind: "success", orderId, paymentKey, amount };
  }
  return { kind: "fail", orderId: q.get("orderId"), code: q.get("code") ?? "", message: q.get("message") ?? "" };
}
