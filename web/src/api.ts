export type Partition = { partition: number; endOffset: number; bookmark: number; applied: number; duplicates: number };

export type UsageRow = {
  tenantId: string;
  model: string;
  metricType: string;
  status: string;
  startedHour: string;
  periodId: string;
  amount: number;
  eventCount: number;
};

export type InvoiceLine = {
  usagePeriodId: string;
  model: string;
  metricType: string;
  quantity: number;
  unitPrice: number;
  amount: number;
  priceFrom: string;
};

export type Invoice = {
  invoiceId: number;
  tenantId: string;
  periodId: string;
  exactAmount: number;
  totalAmount: number;
  reconciliationStatus: string;
  lines: InvoiceLine[];
};

export type Refund = {
  refundId: number;
  invoiceId: number;
  amount: number;
  status: "REQUESTED" | "SUCCEEDED" | "FAILED" | "NEEDS_ATTENTION";
  attempts: number;
  lastError: string | null;
};

export type Payment = {
  paymentId: number;
  orderId: string;
  amount: number;
  status: "REQUESTED" | "CONFIRMING" | "PAID" | "FAILED" | "SUPERSEDED" | "NEEDS_ATTENTION";
  provider: string;
  lastError: string | null;
  attempts: number;
  invoiceCount: number;
};

export type Account = {
  tenantId: string;
  due: { invoiceId: number; periodId: string; amount: number }[];
  dueTotal: number;
  minimumAmount: number;
  payable: boolean;
  notPayableReason: string | null;
  openPayment: Payment | null;
};

export type Checkout = {
  orderId: string;
  amount: number;
  orderName: string;
  provider: string;
  clientKey: string | null;
  autoPaymentKey: string | null;
};

export type Settlement = {
  invoiceId: number;
  tenantId: string;
  periodId: string;
  invoicedTotal: number;
  adjustedExact: number;
  adjustedTotal: number;
  paid: number;
  refunded: number;
  refundPending: number;
  payment: Payment | null;
  adjustments: { adjustmentId: number; eventId: string; exactAmount: number; reason: string }[];
  refunds: Refund[];
};

export type ReconDiff = {
  tenantId: string;
  model: string;
  metricType: string;
  status: string;
  startedHour: string;
  periodId: string;
  archiveAmount: number;
  dbAmount: number;
  archiveEvents: number;
  dbEvents: number;
};

export type Reconciliation = {
  runId: number | null;
  ingestedDate: string;
  status: "MATCHED" | "MISMATCHED" | "NOT_READY";
  archiveEvents: number;
  dbEvents: number;
  archiveTokens: number;
  dbTokens: number;
  diffCount: number;
  diffs: ReconDiff[];
  reason: string | null;
  checkedAt: string;
};

export type Overview = {
  demoEnabled: boolean;
  archive: { present: boolean; running: boolean; archived: number; behind: number; sizeBytes: number };
  reconciliations: Reconciliation[];
  periods: {
    periodId: string;
    status: "OPEN" | "CLOSED";
    graceUntil: string;
    closedAt: string | null;
    tenants: number;
    invoices: number;
    invoicedTotal: number;
    carriedInTokens: number;
  }[];
  invoiceCount: number;
  settlements: Settlement[];
  accounts: Account[];
  gateway: {
    name: string;
    tossKeys: "MISSING" | "DUMMY" | "TEST";
    minimumAmount: number;
    paymentsNeedingAttention: number;
    failingRefunds: boolean;
    charged: number | null;
    refunded: number | null;
    refundsNeedingAttention: number;
  } | null;
  queue: { accepted: number; consumed: number; waiting: number; partitions: Partition[] };
  worker: {
    present: boolean;
    running: boolean;
    workers: { name: string; running: boolean; killed: boolean; partitions: number[] }[];
    distinctEvents: number; duplicatesDropped: number;
  };
  usage: {
    succeededEvents: number;
    failedEvents: number;
    billableTokens: number;
    failedTokens: number;
    tenantCount: number;
    rowCount: number;
    topTenants: { tenantId: string; tokens: number }[];
    rows: UsageRow[];
  };
  invoices: Invoice[];
  bulk: BulkStatus | null;
  operation: {
    runId: number;
    state: "RUNNING" | "PAUSED" | "DONE" | "STOPPED" | "BLOCKED" | "FAILED";
    month: string;
    day: number;
    line: string;
    sent: number;
    notAccepted: number;
    maxEvents: number;
    realSeconds: number;
    source: string | null;
    steps: { key: string; title: string; state: "WAITING" | "RUNNING" | "DONE" | "SKIPPED" | "BLOCKED"; result: string | null }[];
    reasons: string[];
  } | null;
};

export type BulkStatus = {
  runId: number;
  requested: number;
  sent: number;
  accepted: number;
  notAccepted: number;
  applied: number;
  state: "SENDING" | "CATCHING_UP" | "DONE" | "TIMED_OUT";
  sendSeconds: number | null;
  totalSeconds: number | null;
  stoppedEarly: boolean;
  source: string | null;
};

/**
 * 서버 주소. 비어 있으면 화면과 같은 주소의 /v1 을 부른다(개발 서버의 프록시, 또는 한 주소로 묶은 배포).
 * 화면과 서버가 다른 주소에 있으면 빌드할 때 VITE_API_URL 에 서버 주소를 넣는다.
 */
export const API_BASE = ((import.meta.env.VITE_API_URL as string | undefined) ?? "").replace(/\/$/, "");
export const api = (path: string) => API_BASE + path;

// ---------- 누구로 보이는가 ----------
// 화면은 입장권을 들고 다니기만 한다. 무엇을 할 수 있는지는 서버가 요청마다 확인한다.

const OPERATOR_KEY = "access-operator";
const CUSTOMER_KEY = "access-customer";
const VISITOR_KEY = "access-visitor";

export type Me = { open: boolean; role: "VISITOR" | "CUSTOMER" | "OPERATOR"; tenantId: string; operatorLogin: boolean; visitorBulkLimit: number };

function visitorId(): string {
  let id = window.sessionStorage.getItem(VISITOR_KEY);
  if (!id) {
    id = crypto.randomUUID();
    window.sessionStorage.setItem(VISITOR_KEY, id);
  }
  return id;
}

export function customerEntry(): { tenantId: string; token: string } | null {
  try {
    return JSON.parse(window.sessionStorage.getItem(CUSTOMER_KEY) ?? "null");
  } catch {
    return null;
  }
}

/** 요청에 붙일 머리말. 운영자 입장권이 있으면 그것을, 없으면 체험 고객의 것을 쓴다. */
export function accessHeaders(): Record<string, string> {
  const token = window.sessionStorage.getItem(OPERATOR_KEY) ?? customerEntry()?.token;
  return { "X-Visitor": visitorId(), ...(token ? { Authorization: `Bearer ${token}` } : {}) };
}

export async function getMe(): Promise<Me> {
  let res = await fetch(api("/v1/auth/me"), { headers: accessHeaders() });
  if (res.status === 401) {
    // 입장권의 기한이 지났거나 서버가 다시 켜졌다. 버리고 방문자로 다시 묻는다.
    signOut();
    res = await fetch(api("/v1/auth/me"), { headers: accessHeaders() });
  }
  if (!res.ok) throw new Error(`서버 응답 ${res.status}`);
  return (await res.json()) as Me;
}

export async function operatorLogin(password: string): Promise<void> {
  const data = (await post("/v1/auth/operator", { password })) as { token: string };
  window.sessionStorage.setItem(OPERATOR_KEY, data.token);
}

export async function enterAsCustomer(tenantId: string): Promise<void> {
  const data = (await post("/v1/portal/enter", { tenantId })) as { tenantId: string; token: string };
  window.sessionStorage.setItem(CUSTOMER_KEY, JSON.stringify(data));
}

export function signOut(): void {
  window.sessionStorage.removeItem(OPERATOR_KEY);
  window.sessionStorage.removeItem(CUSTOMER_KEY);
}

export function operatorSignOut(): void {
  window.sessionStorage.removeItem(OPERATOR_KEY);
}

/** 서버가 깨어 있는지. 꺼져 있다가 요청을 받고 켜지는 곳에서는 이 요청이 서버를 깨운다. */
export async function ping(): Promise<boolean> {
  try {
    const res = await fetch(api("/v1/ping"), { cache: "no-store" });
    return res.ok;
  } catch {
    return false;
  }
}

export async function getOverview(): Promise<Overview> {
  const res = await fetch(api("/v1/overview"), { headers: accessHeaders() });
  if (!res.ok) throw new Error(`서버 응답 ${res.status}`);
  const data = (await res.json()) as Overview;
  // 서버가 화면보다 예전 것이어도 화면이 깨지지 않게 한다.
  return {
    ...data,
    reconciliations: data.reconciliations ?? [],
    periods: data.periods ?? [],
    settlements: data.settlements ?? [],
    accounts: data.accounts ?? [],
  };
}

export async function post(path: string, body?: unknown): Promise<unknown> {
  const res = await fetch(api(path), {
    method: "POST",
    headers: { "Content-Type": "application/json", ...accessHeaders() },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    const d = data as { error?: string; reasons?: string[] };
    throw new Error(d.reasons?.join(" / ") ?? d.error ?? `서버 응답 ${res.status}`);
  }
  return data;
}
