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
  return res.json();
}

export async function post(path: string, body?: unknown): Promise<unknown> {
  const res = await fetch(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error((data as { error?: string }).error ?? `서버 응답 ${res.status}`);
  return data;
}
