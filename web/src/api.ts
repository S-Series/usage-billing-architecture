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

export async function getOverview(): Promise<Overview> {
  const res = await fetch("/v1/overview");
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
  const res = await fetch(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    const d = data as { error?: string; reasons?: string[] };
    throw new Error(d.reasons?.join(" / ") ?? d.error ?? `서버 응답 ${res.status}`);
  }
  return data;
}
