package dev.usagebilling.overview;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.usagebilling.AppProperties;
import dev.usagebilling.demo.BulkSender;
import dev.usagebilling.worker.UsageWorker;

/**
 * 단계별 현재 숫자를 한 번에 돌려준다. 값은 모두 큐와 DB에서 지금 읽은 것이다.
 */
@RestController
public class OverviewController implements DisposableBean {

	public record Partition(int partition, long endOffset, long bookmark) {
	}

	public record Queue(long accepted, long consumed, long waiting, List<Partition> partitions) {
	}

	public record Worker(boolean present, boolean running, List<Integer> partitions, long distinctEvents,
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

	public record InvoiceLine(String model, String metricType, long quantity, BigDecimal unitPrice,
			BigDecimal amount, String priceFrom) {
	}

	public record Invoice(long invoiceId, String tenantId, String periodId, BigDecimal exactAmount,
			BigDecimal totalAmount, String reconciliationStatus, List<InvoiceLine> lines) {
	}

	public record Overview(boolean demoEnabled, Queue queue, Worker worker, Usage usage, List<Invoice> invoices,
			BulkSender.Status bulk) {
	}

	private final Admin admin;
	private final JdbcClient jdbc;
	private final AppProperties props;
	private final ObjectProvider<UsageWorker> worker;
	private final boolean demoEnabled;
	private final ObjectProvider<BulkSender> bulk;

	public OverviewController(KafkaAdmin kafkaAdmin, JdbcClient jdbc, AppProperties props,
			ObjectProvider<UsageWorker> worker, ObjectProvider<BulkSender> bulk,
			@Value("${app.demo.enabled:false}") boolean demoEnabled) {
		this.bulk = bulk;
		this.admin = Admin.create(kafkaAdmin.getConfigurationProperties());
		this.jdbc = jdbc;
		this.props = props;
		this.worker = worker;
		this.demoEnabled = demoEnabled;
	}

	@GetMapping("/v1/overview")
	public Overview overview() throws Exception {
		Queue queue = queue();
		long distinct = jdbc.sql("SELECT count(*) FROM processed_events").query(Long.class).single();
		UsageWorker w = worker.getIfAvailable();
		return new Overview(demoEnabled, queue,
				new Worker(w != null, w != null && w.isRunning(), w == null ? List.of() : w.assignedPartitions(), distinct, queue.consumed() - distinct), usage(),
				invoices(), bulk.stream().findFirst().map(BulkSender::status).orElse(null));
	}

	private Queue queue() throws Exception {
		Map<TopicPartition, OffsetSpec> request = new HashMap<>();
		for (int p = 0; p < props.topicPartitions(); p++) {
			request.put(new TopicPartition(props.topic(), p), OffsetSpec.latest());
		}
		var ends = admin.listOffsets(request).all().get(5, TimeUnit.SECONDS);
		Map<Integer, Long> bookmarks = new HashMap<>();
		jdbc.sql("SELECT partition_no, next_offset FROM queue_offsets WHERE topic = :topic")
			.param("topic", props.topic())
			.query((rs, n) -> bookmarks.put(rs.getInt(1), rs.getLong(2)))
			.list();
		List<Partition> partitions = ends.entrySet()
			.stream()
			.map(e -> new Partition(e.getKey().partition(), e.getValue().offset(),
					bookmarks.getOrDefault(e.getKey().partition(), 0L)))
			.sorted(java.util.Comparator.comparingInt(Partition::partition))
			.toList();
		long accepted = partitions.stream().mapToLong(Partition::endOffset).sum();
		long consumed = partitions.stream().mapToLong(Partition::bookmark).sum();
		return new Queue(accepted, consumed, accepted - consumed, partitions);
	}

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
				  FROM invoices ORDER BY tenant_id, period_id LIMIT 20
				""").query((rs, n) -> {
			long id = rs.getLong(1);
			List<InvoiceLine> lines = jdbc.sql("""
					SELECT l.model, l.metric_type, l.quantity, l.unit_price, l.amount,
					       to_char(p.effective_from AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI')
					  FROM invoice_lines l JOIN price_versions p USING (price_version_id)
					 WHERE l.invoice_id = :id
					 ORDER BY l.model, l.metric_type, p.effective_from
					""")
				.param("id", id)
				.query((r, i) -> new InvoiceLine(r.getString(1), r.getString(2), r.getLong(3),
						r.getBigDecimal(4).stripTrailingZeros(), r.getBigDecimal(5).stripTrailingZeros(),
						r.getString(6)))
				.list();
			return new Invoice(id, rs.getString(2), rs.getString(3), rs.getBigDecimal(4).stripTrailingZeros(),
					rs.getBigDecimal(5), rs.getString(6), lines);
		}).list();
	}

	@Override
	public void destroy() {
		admin.close();
	}
}
