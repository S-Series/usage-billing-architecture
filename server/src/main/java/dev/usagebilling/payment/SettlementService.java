package dev.usagebilling.payment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import dev.usagebilling.archive.RawArchive;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 결제, 번복, 환불.
 *
 * 초과 청구를 되돌릴 때 집계와 청구서는 고치지 않고 차감 기록을 덧붙인다 (C-14).
 * 이미 받은 돈이 있으면 곧바로 환불한다. 환불은 바깥 시스템을 부르는 일이라
 * "환불할 것을 먼저 적는다, 부른다, 결과를 적는다"의 세 걸음으로 나누고,
 * 중간에 어디서 끊겨도 같은 키로 다시 불러 이어 갈 수 있게 한다.
 */
@Service
@ConditionalOnProperty(name = "app.role.billing", havingValue = "true", matchIfMissing = true)
public class SettlementService implements DisposableBean {

	private static final Logger log = LoggerFactory.getLogger(SettlementService.class);

	public record Adjustment(long adjustmentId, String eventId, BigDecimal exactAmount, String reason,
			Instant createdAt) {
	}

	public record Refund(long refundId, long invoiceId, BigDecimal amount, String status, int attempts,
			String lastError, Instant requestedAt, Instant completedAt) {
	}

	public record Payment(long paymentId, BigDecimal amount, String status, String provider, String lastError) {
	}

	/**
	 * 청구서 한 장의 정산 상태.
	 * adjustedTotal은 번복분을 뺀 금액을 다시 한 번 반올림한 값이고, 고객이 최종으로 내야 맞는 돈이다.
	 */
	public record Settlement(long invoiceId, String tenantId, String periodId, BigDecimal invoicedTotal,
			BigDecimal adjustedExact, BigDecimal adjustedTotal, BigDecimal paid, BigDecimal refunded,
			BigDecimal refundPending, Payment payment, List<Adjustment> adjustments, List<Refund> refunds) {
	}

	public static class Rejected extends RuntimeException {

		public Rejected(String message) {
			super(message);
		}
	}

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final PaymentGateway gateway;

	private final RawArchive archive;

	private final ObjectMapper json;

	private final Clock clock;

	private final int maxAttempts;

	private final ScheduledExecutorService retrier = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "refund-retrier");
		t.setDaemon(true);
		return t;
	});

	public SettlementService(JdbcClient jdbc, TransactionTemplate tx, PaymentGateway gateway, RawArchive archive,
			ObjectMapper json, Clock clock, @Value("${app.refund.max-attempts}") int maxAttempts,
			@Value("${app.refund.retry-ms}") long retryMs) {
		this.jdbc = jdbc;
		this.tx = tx;
		this.gateway = gateway;
		this.archive = archive;
		this.json = json;
		this.clock = clock;
		this.maxAttempts = maxAttempts;
		retrier.scheduleWithFixedDelay(this::retryPending, retryMs, retryMs, TimeUnit.MILLISECONDS);
	}

	// ---------- 결제 ----------

	/** 청구서를 결제한다. 번복이 먼저 있었다면 줄어든 금액만 받는다. */
	public Settlement pay(String tenantId, String periodId) {
		long invoiceId = invoiceId(tenantId, periodId);
		// 1. 결제할 것을 먼저 적는다. 청구서 한 장에 결제는 한 건뿐이다.
		Object[] request = tx.execute(s -> {
			lockInvoice(invoiceId);
			Settlement now = settlement(invoiceId);
			if (now.payment() != null && now.payment().status().equals("PAID")) {
				throw new Rejected("이미 결제된 청구서입니다");
			}
			if (now.adjustedTotal().signum() <= 0) {
				throw new Rejected("받을 금액이 없습니다");
			}
			String key = "pay-" + invoiceId;
			jdbc.sql("""
					INSERT INTO payments (invoice_id, amount, status, provider, idempotency_key)
					VALUES (:invoice, :amount, 'REQUESTED', :provider, :key)
					ON CONFLICT (invoice_id) DO UPDATE
					   SET status = 'REQUESTED', last_error = NULL, requested_at = now()
					""")
				.param("invoice", invoiceId)
				.param("amount", now.adjustedTotal())
				.param("provider", gateway.name())
				.param("key", key)
				.update();
			// 실패했던 결제를 다시 시도하는 경우 처음에 적은 금액 그대로 보낸다. 같은 키에는 같은 금액이어야 한다.
			BigDecimal amount = jdbc.sql("SELECT amount FROM payments WHERE invoice_id = :invoice")
				.param("invoice", invoiceId)
				.query(BigDecimal.class)
				.single();
			return new Object[] { key, amount };
		});
		// 2. 결제 회사를 부른다. 트랜잭션 밖이다.
		String key = (String) request[0];
		try {
			String paymentKey = gateway.charge(key, "invoice-" + invoiceId, (BigDecimal) request[1],
					tenantId + " " + periodId + " 사용료");
			// 3. 결과를 적는다. 결제가 진행되는 사이에 번복이 있었다면 더 받은 만큼을 바로 환불로 넘긴다.
			Long refundId = tx.execute(s -> {
				lockInvoice(invoiceId);
				jdbc.sql("""
						UPDATE payments SET status = 'PAID', provider_payment_key = :paymentKey, completed_at = :now
						 WHERE invoice_id = :invoice
						""")
					.param("paymentKey", paymentKey)
					.param("now", Timestamp.from(clock.instant()))
					.param("invoice", invoiceId)
					.update();
				return requestRefundIfOverpaid(invoiceId, "after-payment");
			});
			if (refundId != null) {
				attempt(refundId);
			}
		}
		catch (PaymentGateway.GatewayException e) {
			jdbc.sql("UPDATE payments SET status = 'FAILED', last_error = :error WHERE invoice_id = :invoice")
				.param("error", e.getMessage())
				.param("invoice", invoiceId)
				.update();
		}
		return settlement(invoiceId);
	}

	// ---------- 번복 ----------

	/**
	 * 이벤트 하나를 초과 청구로 보고 되돌린다.
	 * 금액은 원본 보관소의 그 이벤트와, 요청 시각의 단가로 다시 계산한다.
	 */
	public Settlement reverse(String eventId, String reason) {
		if (reason == null || reason.isBlank()) {
			throw new Rejected("번복 사유가 필요합니다");
		}
		JsonNode event = findInArchive(eventId)
			.orElseThrow(() -> new Rejected("원본 보관소에 그런 event_id가 없습니다: " + eventId));
		if (!event.get("status").asString().equals("succeeded")) {
			throw new Rejected("실패한 호출이라 청구된 적이 없습니다");
		}
		String tenantId = event.get("tenant_id").asString();
		Instant started = Instant.parse(event.get("started_at").asString());
		Instant completed = Instant.parse(event.get("completed_at").asString());
		String usagePeriod = java.time.YearMonth.from(completed.atOffset(java.time.ZoneOffset.UTC)).toString();
		String billingPeriod = jdbc
			.sql("SELECT coalesce(billing_period_id, :usagePeriod) FROM processed_events WHERE event_id = :id")
			.param("usagePeriod", usagePeriod)
			.param("id", eventId)
			.query(String.class)
			.optional()
			.orElseThrow(() -> new Rejected("집계에 반영된 적이 없는 이벤트입니다"));
		// 열려 있는 달은 아직 숫자가 굳지 않았다. 마감되어 청구서에 실린 것만 번복한다.
		boolean closed = jdbc.sql("SELECT status = 'CLOSED' FROM billing_periods WHERE period_id = :period")
			.param("period", billingPeriod)
			.query(Boolean.class)
			.optional()
			.orElse(false);
		if (!closed) {
			throw new Rejected(billingPeriod + "은 아직 마감되지 않았습니다. 마감 뒤에 번복할 수 있습니다");
		}
		long invoiceId = jdbc.sql("SELECT invoice_id FROM invoices WHERE tenant_id = :tenant AND period_id = :period")
			.param("tenant", tenantId)
			.param("period", billingPeriod)
			.query(Long.class)
			.optional()
			.orElseThrow(() -> new Rejected(billingPeriod + " 청구서가 없습니다"));

		BigDecimal amount = BigDecimal.ZERO;
		for (String metric : List.of("input_tokens", "output_tokens")) {
			long tokens = event.get("usage").get(metric).asLong();
			if (tokens == 0) {
				continue;
			}
			BigDecimal unitPrice = jdbc.sql("""
					SELECT unit_price FROM price_versions
					 WHERE model = :model AND metric_type = :metric
					   AND :started >= effective_from AND (effective_to IS NULL OR :started < effective_to)
					""")
				.param("model", event.get("model").asString())
				.param("metric", metric)
				.param("started", Timestamp.from(started))
				.query(BigDecimal.class)
				.single();
			amount = amount.add(unitPrice.multiply(BigDecimal.valueOf(tokens)));
		}
		BigDecimal exactAmount = amount;

		// 차감 기록과 환불할 것을 한 트랜잭션으로 적는다. 둘 중 하나만 남는 일이 없다.
		Long refundId = tx.execute(s -> {
			lockInvoice(invoiceId);
			int inserted = jdbc.sql("""
					INSERT INTO billing_adjustments (invoice_id, tenant_id, event_id, exact_amount, reason)
					VALUES (:invoice, :tenant, :event, :amount, :reason)
					ON CONFLICT (event_id) DO NOTHING
					""")
				.param("invoice", invoiceId)
				.param("tenant", tenantId)
				.param("event", eventId)
				.param("amount", exactAmount)
				.param("reason", reason)
				.update();
			if (inserted == 0) {
				throw new Rejected("이미 번복한 이벤트입니다");
			}
			return requestRefundIfOverpaid(invoiceId, "reversal-" + eventId);
		});
		if (refundId != null) {
			attempt(refundId);
		}
		return settlement(invoiceId);
	}

	/**
	 * 받은 돈이 지금 맞는 청구액보다 많으면 그 차이만큼 환불할 것을 적는다. 호출한 쪽의 트랜잭션 안에서 돈다.
	 * 이미 적어 둔 환불(끝난 것, 진행 중인 것, 사람이 봐야 하는 것)은 모두 돌려준 것으로 친다.
	 * @return 새로 적은 환불의 번호. 환불할 것이 없으면 null
	 */
	private Long requestRefundIfOverpaid(long invoiceId, String cause) {
		Settlement now = settlement(invoiceId);
		if (now.payment() == null || !now.payment().status().equals("PAID")) {
			// 아직 받은 돈이 없다. 환불할 것은 없고, 결제할 때 줄어든 금액만 받는다.
			return null;
		}
		BigDecimal due = now.paid().subtract(now.adjustedTotal()).subtract(now.refunded()).subtract(now.refundPending());
		if (due.signum() <= 0) {
			return null;
		}
		return jdbc.sql("""
				INSERT INTO refunds (invoice_id, payment_id, amount, status, idempotency_key)
				VALUES (:invoice, :payment, :amount, 'REQUESTED', :key)
				RETURNING refund_id
				""")
			.param("invoice", invoiceId)
			.param("payment", now.payment().paymentId())
			.param("amount", due)
			.param("key", "refund-" + invoiceId + "-" + cause)
			.query(Long.class)
			.single();
	}

	// ---------- 환불 ----------

	/** 환불 한 건을 결제 회사에 요청하고 결과를 적는다. 여러 번 불러도 결제 회사는 한 번만 환불한다. */
	public void attempt(long refundId) {
		var row = jdbc.sql("""
				SELECT r.idempotency_key, r.amount, r.status, p.provider_payment_key
				  FROM refunds r JOIN payments p USING (payment_id)
				 WHERE r.refund_id = :id
				""")
			.param("id", refundId)
			.query((rs, n) -> new Object[] { rs.getString(1), rs.getBigDecimal(2), rs.getString(3), rs.getString(4) })
			.optional()
			.orElseThrow(() -> new Rejected("그런 환불이 없습니다"));
		if (row[2].equals("SUCCEEDED")) {
			return;
		}
		try {
			String refundKey = gateway.refund((String) row[0], (String) row[3], (BigDecimal) row[1], "초과 청구 번복");
			jdbc.sql("""
					UPDATE refunds
					   SET status = 'SUCCEEDED', provider_refund_key = :key, attempts = attempts + 1,
					       last_attempt_at = :now, completed_at = :now, last_error = NULL
					 WHERE refund_id = :id AND status <> 'SUCCEEDED'
					""").param("key", refundKey).param("now", Timestamp.from(clock.instant())).param("id", refundId).update();
		}
		catch (PaymentGateway.GatewayException e) {
			// 실패했거나, 처리는 됐는데 응답을 못 받았을 수 있다. 어느 쪽인지 알 수 없으므로 같은 키로 다시 묻는다.
			// 정해 둔 횟수를 넘으면 사람이 보도록 남긴다. 지우지 않는다.
			jdbc.sql("""
					UPDATE refunds
					   SET attempts = attempts + 1, last_attempt_at = :now, last_error = :error,
					       status = CASE WHEN attempts + 1 >= :max THEN 'NEEDS_ATTENTION' ELSE 'FAILED' END
					 WHERE refund_id = :id AND status <> 'SUCCEEDED'
					""")
				.param("now", Timestamp.from(clock.instant()))
				.param("error", e.getMessage())
				.param("max", maxAttempts)
				.param("id", refundId)
				.update();
		}
	}

	/** 사람이 확인한 뒤 다시 시도시킨다. 횟수를 처음부터 다시 센다. */
	public void retryByOperator(long refundId) {
		jdbc.sql("UPDATE refunds SET status = 'FAILED', attempts = 0 WHERE refund_id = :id AND status = 'NEEDS_ATTENTION'")
			.param("id", refundId)
			.update();
		attempt(refundId);
	}

	/** 끝나지 않은 환불을 다시 시도한다. 프로그램이 중간에 죽었다 살아나도 여기서 이어진다. */
	private void retryPending() {
		try {
			List<Long> ids = jdbc.sql("""
					SELECT refund_id FROM refunds WHERE status IN ('REQUESTED', 'FAILED') ORDER BY refund_id
					""").query(Long.class).list();
			ids.forEach(this::attempt);
		}
		catch (Exception e) {
			log.warn("refund retry failed: {}", e.toString());
		}
	}

	// ---------- 조회 ----------

	public Settlement settlement(String tenantId, String periodId) {
		return settlement(invoiceId(tenantId, periodId));
	}

	public Settlement settlement(long invoiceId) {
		Object[] invoice = jdbc.sql("""
				SELECT tenant_id, period_id, exact_amount, total_amount FROM invoices WHERE invoice_id = :id
				""")
			.param("id", invoiceId)
			.query((rs, n) -> new Object[] { rs.getString(1), rs.getString(2), rs.getBigDecimal(3),
					rs.getBigDecimal(4) })
			.single();
		List<Adjustment> adjustments = jdbc.sql("""
				SELECT adjustment_id, event_id, exact_amount, reason, created_at
				  FROM billing_adjustments WHERE invoice_id = :id ORDER BY adjustment_id
				""")
			.param("id", invoiceId)
			.query((rs, n) -> new Adjustment(rs.getLong(1), rs.getString(2), rs.getBigDecimal(3), rs.getString(4),
					rs.getTimestamp(5).toInstant()))
			.list();
		List<Refund> refunds = refunds("WHERE invoice_id = :id", invoiceId);
		Payment payment = jdbc.sql("""
				SELECT payment_id, amount, status, provider, last_error FROM payments WHERE invoice_id = :id
				""")
			.param("id", invoiceId)
			.query((rs, n) -> new Payment(rs.getLong(1), rs.getBigDecimal(2), rs.getString(3), rs.getString(4),
					rs.getString(5)))
			.optional()
			.orElse(null);
		BigDecimal reversed = adjustments.stream().map(Adjustment::exactAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
		// 번복분을 빼고 처음부터 다시 한 번만 반올림한다. 반올림한 금액끼리 빼지 않는다 (C-11).
		BigDecimal adjustedExact = ((BigDecimal) invoice[2]).subtract(reversed).max(BigDecimal.ZERO);
		BigDecimal adjustedTotal = adjustedExact.setScale(0, RoundingMode.HALF_UP);
		BigDecimal paid = payment != null && payment.status().equals("PAID") ? payment.amount() : BigDecimal.ZERO;
		BigDecimal refunded = sum(refunds, "SUCCEEDED");
		BigDecimal pending = sum(refunds, "REQUESTED").add(sum(refunds, "FAILED")).add(sum(refunds, "NEEDS_ATTENTION"));
		return new Settlement(invoiceId, (String) invoice[0], (String) invoice[1], (BigDecimal) invoice[3],
				adjustedExact, adjustedTotal, paid, refunded, pending, payment, adjustments, refunds);
	}

	/** 자동 재시도를 다 쓰고도 끝나지 않아 사람이 봐야 하는 환불. */
	public List<Refund> needingAttention() {
		return refunds("WHERE status = 'NEEDS_ATTENTION' AND :id = :id", 0L);
	}

	public List<Settlement> settlementsWithActivity(int limit) {
		List<Settlement> result = new ArrayList<>();
		jdbc.sql("""
				SELECT invoice_id FROM invoices i
				 WHERE EXISTS (SELECT 1 FROM payments p WHERE p.invoice_id = i.invoice_id)
				    OR EXISTS (SELECT 1 FROM billing_adjustments a WHERE a.invoice_id = i.invoice_id)
				 ORDER BY invoice_id LIMIT :limit
				""").param("limit", limit).query(Long.class).list().forEach(id -> result.add(settlement(id)));
		return result;
	}

	private List<Refund> refunds(String where, long id) {
		return jdbc.sql("""
				SELECT refund_id, invoice_id, amount, status, attempts, last_error, requested_at, completed_at
				  FROM refunds %s ORDER BY refund_id
				""".formatted(where))
			.param("id", id)
			.query((rs, n) -> new Refund(rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3), rs.getString(4),
					rs.getInt(5), rs.getString(6), rs.getTimestamp(7).toInstant(),
					rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toInstant()))
			.list();
	}

	private static BigDecimal sum(List<Refund> refunds, String status) {
		return refunds.stream()
			.filter(r -> r.status().equals(status))
			.map(Refund::amount)
			.reduce(BigDecimal.ZERO, BigDecimal::add);
	}

	private long invoiceId(String tenantId, String periodId) {
		return jdbc.sql("SELECT invoice_id FROM invoices WHERE tenant_id = :tenant AND period_id = :period")
			.param("tenant", tenantId)
			.param("period", periodId)
			.query(Long.class)
			.optional()
			.orElseThrow(() -> new Rejected("그런 청구서가 없습니다"));
	}

	/** 한 청구서의 결제, 번복, 환불 계산이 서로 엇갈리지 않게 줄을 세운다. */
	private void lockInvoice(long invoiceId) {
		jdbc.sql("SELECT invoice_id FROM invoices WHERE invoice_id = :id FOR UPDATE").param("id", invoiceId)
			.query(Long.class)
			.single();
	}

	private Optional<JsonNode> findInArchive(String eventId) {
		String needle = "\"event_id\":\"" + eventId + "\"";
		JsonNode[] found = new JsonNode[1];
		for (var date : archive.dates()) {
			archive.forEachLine(date, line -> {
				if (found[0] == null && line.contains(needle)) {
					found[0] = json.readTree(line);
				}
			});
			if (found[0] != null) {
				break;
			}
		}
		return Optional.ofNullable(found[0]);
	}

	@Override
	public void destroy() {
		retrier.shutdownNow();
	}
}
