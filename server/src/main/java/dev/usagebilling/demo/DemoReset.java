package dev.usagebilling.demo;

import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import dev.usagebilling.archive.LocalFolderArchive;
import dev.usagebilling.overview.QueueStats;
import dev.usagebilling.payment.FakePaymentGateway;
import dev.usagebilling.worker.WorkerGroup;

/**
 * 시연용 완전 초기화. 사용량, 집계, 청구서, 결제와 환불, 번복, 대사 결과, 원본 보관을 함께 비운다.
 * 단가표와 고객은 남긴다. 한쪽만 비우면 대사가 어긋나므로 반드시 함께 비운다.
 *
 * 책갈피와 보관 위치가 이미 큐의 끝에 있을 때만 초기화를 받아, 큐에 남은 예전 이벤트가 다시 읽히지 않게 한다.
 * 그 위치를 기준점으로 적어 건수를 0부터 다시 세고, 큐(Kafka)에 쌓인 것은 그 끝까지 지워 자리를 돌려받는다.
 * 결제 회사(토스) 쪽에 남은 기록은 여기서 지울 수 없다.
 */
@Component
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true")
public class DemoReset {

	public static class NotNow extends RuntimeException {

		public NotNow(String message) {
			super(message);
		}
	}

	public record Result(long events, long usageRows, long invoices, long payments, long refunds, long archiveFiles) {
	}

	private static final List<String> TABLES = List.of("refunds", "billing_adjustments", "payment_invoices", "payments",
			"fake_gateway_ledger", "invoice_lines", "invoices", "reconciliation_diffs", "reconciliation_runs",
			"usage_sharded", "processed_events", "billing_periods");

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final QueueStats queueStats;

	private final LocalFolderArchive archive;

	private final BulkSender bulk;

	private final ObjectProvider<WorkerGroup> workers;

	private final FakePaymentGateway fake;

	public DemoReset(JdbcClient jdbc, TransactionTemplate tx, QueueStats queueStats, LocalFolderArchive archive,
			BulkSender bulk, ObjectProvider<WorkerGroup> workers, FakePaymentGateway fake) {
		this.jdbc = jdbc;
		this.tx = tx;
		this.queueStats = queueStats;
		this.archive = archive;
		this.bulk = bulk;
		this.workers = workers;
		this.fake = fake;
	}

	public synchronized Result reset() throws Exception {
		if (bulk.isActive()) {
			throw new NotNow("대량 전송이 끝난 뒤에 초기화할 수 있습니다");
		}
		QueueStats.Queue queue = queueStats.read();
		if (queue.waiting() != 0) {
			throw new NotNow("큐에 기다리는 건이 " + queue.waiting() + "건 있습니다. 모두 처리된 뒤에 초기화할 수 있습니다");
		}
		for (QueueStats.Partition p : queue.partitions()) {
			if (archive.nextOffset(p.partition()) != p.endOffset()) {
				throw new NotNow("원본 보관소가 큐를 끝까지 읽지 못했습니다. 잠시 뒤 다시 눌러 주세요");
			}
		}
		long openPayments = jdbc.sql("SELECT count(*) FROM payments WHERE status = 'CONFIRMING'")
			.query(Long.class)
			.single();
		if (openPayments > 0) {
			throw new NotNow("결제 회사에 확정을 묻는 중인 결제가 있습니다. 끝난 뒤에 초기화할 수 있습니다");
		}
		Result result = tx.execute(s -> {
			Result counted = new Result(count("processed_events"), count("usage_sharded"), count("invoices"),
					count("payments"), count("refunds"), 0);
			jdbc.sql("TRUNCATE " + String.join(", ", TABLES) + " RESTART IDENTITY").update();
			// 여기서부터 다시 센다.
			jdbc.sql("UPDATE queue_offsets SET baseline_offset = next_offset, applied_count = 0, duplicate_count = 0")
				.update();
			return counted;
		});
		long files = archive.clearRaw();
		// 책갈피와 보관 위치가 모두 큐의 끝에 있으므로, 큐에 남은 예전 이벤트는 다시 읽을 일이 없다. 자리를 돌려받는다.
		try {
			queueStats.trimToEnd();
		}
		catch (Exception e) {
			org.slf4j.LoggerFactory.getLogger(DemoReset.class).warn("queue not trimmed: {}", e.toString());
		}
		// 방금 지운 event_id를 워커가 "조금 전에 본 것"으로 기억하고 있으면 다시 보낸 것을 중복으로 버린다.
		workers.ifAvailable(group -> group.workers().forEach(w -> w.forgetRecentEventIds()));
		bulk.forget();
		fake.setFailRefunds(false);
		return new Result(result.events(), result.usageRows(), result.invoices(), result.payments(), result.refunds(),
				files);
	}

	private long count(String table) {
		return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
	}
}
