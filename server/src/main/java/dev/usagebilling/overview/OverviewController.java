package dev.usagebilling.overview;

import java.math.BigDecimal;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.usagebilling.demo.BulkSender;
import dev.usagebilling.reconcile.ReconciliationService;
import dev.usagebilling.worker.WorkerGroup;

/**
 * 단계별 현재 숫자를 한 번에 돌려준다. 값은 모두 큐와 DB에서 지금 읽은 것이다.
 */
@RestController
public class OverviewController {

	public record WorkerInfo(String name, boolean running, boolean killed, List<Integer> partitions) {
	}

	/** @param running 한 대라도 돌고 있으면 true */
	public record Worker(boolean present, boolean running, List<WorkerInfo> workers, long distinctEvents,
			long duplicatesDropped) {
	}

	public record UsageRow(String tenantId, String model, String metricType, String status, String startedHour,
			String periodId, long amount, long eventCount) {
	}

	public record TenantShare(String tenantId, long tokens) {
	}

	public record Usage(long succeededEvents, long failedEvents, long billableTokens, long failedTokens,
			long tenantCount, long rowCount, List<TenantShare> topTenants, List<UsageRow> rows) {
	}

	public record InvoiceLine(String usagePeriodId, String model, String metricType, long quantity,
			BigDecimal unitPrice, BigDecimal amount, String priceFrom) {
	}

	public record Invoice(long invoiceId, String tenantId, String periodId, BigDecimal exactAmount,
			BigDecimal totalAmount, String reconciliationStatus, List<InvoiceLine> lines) {
	}

	/** 원본 보관소. behind는 큐에 들어왔지만 아직 보관하지 않은 건수. */
	public record Archive(boolean present, boolean running, long archived, long behind, long sizeBytes) {
	}

	public record Overview(boolean demoEnabled, QueueStats.Queue queue, Worker worker, Usage usage, List<Invoice> invoices,
			BulkSender.Status bulk, Archive archive, List<ReconciliationService.Result> reconciliations,
			List<dev.usagebilling.billing.PeriodService.Period> periods, long invoiceCount,
			List<dev.usagebilling.payment.SettlementService.Settlement> settlements, Gateway gateway,
			List<dev.usagebilling.payment.SettlementService.Account> accounts,
			dev.usagebilling.demo.LiveOperation.Status operation) {
	}

	/**
	 * 결제 회사. tossKeys는 토스 키가 들어 있는지(MISSING, DUMMY, TEST)만 알려 주고 값은 내보내지 않는다.
	 * charged와 refunded는 가짜 결제 회사 쪽 장부의 합계이고, 가짜가 아니면 비어 있다.
	 */
	public record Gateway(String name, String tossKeys, java.math.BigDecimal minimumAmount, boolean failingRefunds,
			java.math.BigDecimal charged, java.math.BigDecimal refunded, long refundsNeedingAttention,
			long paymentsNeedingAttention) {
	}

	@org.springframework.beans.factory.annotation.Autowired
	private ObjectProvider<dev.usagebilling.payment.SettlementService> settlementService;

	@org.springframework.beans.factory.annotation.Autowired
	private dev.usagebilling.payment.PaymentGateways gateways;

	@org.springframework.beans.factory.annotation.Value("${app.payment.minimum-amount}")
	private java.math.BigDecimal minimumAmount;

	private Gateway gateway() {
		var service = settlementService.getIfAvailable();
		if (service == null) {
			return null;
		}
		var gateway = gateways.active();
		String keys = gateways.tossKeyState().name();
		long refunds = service.needingAttention().size();
		long payments = service.paymentsNeedingAttention().size();
		if (gateway instanceof dev.usagebilling.payment.FakePaymentGateway fake) {
			return new Gateway(gateway.name(), keys, minimumAmount, fake.isFailingRefunds(), fake.totalCharged(),
					fake.totalRefunded(), refunds, payments);
		}
		return new Gateway(gateway.name(), keys, minimumAmount, false, null, null, refunds, payments);
	}

	@org.springframework.beans.factory.annotation.Autowired
	private ObjectProvider<dev.usagebilling.billing.PeriodService> periodService;

	@org.springframework.beans.factory.annotation.Autowired
	private dev.usagebilling.archive.RawArchive rawArchive;

	@org.springframework.beans.factory.annotation.Autowired
	private ObjectProvider<dev.usagebilling.archive.Archiver> archiver;

	@org.springframework.beans.factory.annotation.Autowired
	private ReconciliationService reconciliation;

	private Archive archive(QueueStats.Queue queue) {
		long archived = 0;
		long behind = 0;
		for (QueueStats.Partition p : queue.partitions()) {
			long next = rawArchive.nextOffset(p.partition());
			archived += Math.max(0, next - p.baseline());
			behind += Math.max(0, p.endOffset() - next);
		}
		dev.usagebilling.archive.Archiver a = archiver.getIfAvailable();
		return new Archive(a != null, a != null && a.isRunning(), archived, behind, rawArchive.sizeBytes());
	}

	private final QueueStats queueStats;
	private final JdbcClient jdbc;
	private final ObjectProvider<WorkerGroup> workers;
	private final boolean demoEnabled;
	private final ObjectProvider<BulkSender> bulk;

	public OverviewController(QueueStats queueStats, JdbcClient jdbc, ObjectProvider<WorkerGroup> workers,
			ObjectProvider<BulkSender> bulk,
			@Value("${app.demo.enabled:false}") boolean demoEnabled) {
		this.bulk = bulk;
		this.queueStats = queueStats;
		this.jdbc = jdbc;
		this.workers = workers;
		this.demoEnabled = demoEnabled;
	}

	@GetMapping("/v1/overview")
	public Overview overview() throws Exception {
		QueueStats.Queue queue = queueStats.read();
		WorkerGroup group = workers.getIfAvailable();
		List<WorkerInfo> infos = group == null ? List.of()
				: group.workers()
					.stream()
					.map(w -> new WorkerInfo(w.name(), w.isRunning(), w.isKilled(), w.assignedPartitions()))
					.toList();
		List<Invoice> shown = invoices();
		return new Overview(demoEnabled, queue,
				new Worker(group != null, group != null && group.isRunning(), infos, queue.applied(),
						queue.duplicates()),
				usage(),
				shown, bulk.stream().findFirst().map(b -> b.status(queue.waiting())).orElse(null), archive(queue),
				reconciliation.latest(5),
				periodService.stream().findFirst().map(dev.usagebilling.billing.PeriodService::list).orElse(List.of()),
				jdbc.sql("SELECT count(*) FROM invoices").query(Long.class).single(),
				settlementService.stream()
					.findFirst()
					.map(s -> shown.stream().map(inv -> s.settlement(inv.invoiceId())).toList())
					.orElse(List.of()),
				gateway(),
				settlementService.stream()
					.findFirst()
					.map(s -> shown.stream().map(Invoice::tenantId).distinct().map(s::account).toList())
					.orElse(List.of()),
				liveOperation.stream().findFirst().map(dev.usagebilling.demo.LiveOperation::status).orElse(null));
	}

	@org.springframework.beans.factory.annotation.Autowired
	private ObjectProvider<dev.usagebilling.demo.LiveOperation> liveOperation;

	private Usage usage() {
		List<UsageRow> rows = jdbc.sql("""
				SELECT tenant_id, model, metric_type, status,
				       to_char(started_hour AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI') AS started_hour,
				       period_id, sum(amount)::bigint AS amount, sum(event_count)::bigint AS event_count
				  FROM usage_sharded
				 GROUP BY tenant_id, model, metric_type, status, started_hour, period_id
				 ORDER BY tenant_id, started_hour, model, metric_type
				 LIMIT 30
				""")
			.query((rs, n) -> new UsageRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
					rs.getString(5), rs.getString(6), rs.getLong(7), rs.getLong(8)))
			.list();
		List<TenantShare> top = jdbc.sql("""
				SELECT tenant_id, sum(amount)::bigint FROM usage_sharded
				 WHERE status = 'succeeded' GROUP BY tenant_id ORDER BY 2 DESC, 1 LIMIT 5
				""").query((rs, n) -> new TenantShare(rs.getString(1), rs.getLong(2))).list();
		// 이벤트 한 건은 입력과 출력 두 행에 한 번씩 세어지므로 입력 행만으로 건수를 센다.
		return jdbc.sql("""
				SELECT coalesce(sum(event_count) FILTER (WHERE status = 'succeeded' AND metric_type = 'input_tokens'), 0),
				       coalesce(sum(event_count) FILTER (WHERE status = 'failed' AND metric_type = 'input_tokens'), 0),
				       coalesce(sum(amount) FILTER (WHERE status = 'succeeded'), 0),
				       coalesce(sum(amount) FILTER (WHERE status = 'failed'), 0),
				       count(DISTINCT tenant_id), count(*)
				  FROM usage_sharded
				""").query((rs, n) -> new Usage(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
				rs.getLong(6), top, rows)).single();
	}

	private List<Invoice> invoices() {
		return jdbc.sql("""
				SELECT invoice_id, tenant_id, period_id, exact_amount, total_amount, reconciliation_status
				  FROM invoices
				 ORDER BY (tenant_id LIKE 'vt\\_%'), period_id, total_amount DESC, tenant_id LIMIT 8
				""").query((rs, n) -> {
			long id = rs.getLong(1);
			List<InvoiceLine> lines = jdbc.sql("""
					SELECT l.usage_period_id, l.model, l.metric_type, l.quantity, l.unit_price, l.amount,
					       to_char(p.effective_from AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI')
					  FROM invoice_lines l JOIN price_versions p USING (price_version_id)
					 WHERE l.invoice_id = :id
					 ORDER BY l.usage_period_id DESC, l.model, l.metric_type, p.effective_from
					""")
				.param("id", id)
				.query((r, i) -> new InvoiceLine(r.getString(1), r.getString(2), r.getString(3), r.getLong(4),
						r.getBigDecimal(5).stripTrailingZeros(), r.getBigDecimal(6).stripTrailingZeros(),
						r.getString(7)))
				.list();
			return new Invoice(id, rs.getString(2), rs.getString(3), rs.getBigDecimal(4).stripTrailingZeros(),
					rs.getBigDecimal(5), rs.getString(6), lines);
		}).list();
	}
}
