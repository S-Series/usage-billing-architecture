package dev.usagebilling.payment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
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
 * 이미 받은 돈이 있으면 곧바로 환불한다 (C-36).
 *
 * 결제 회사는 바깥 시스템이라 DB 트랜잭션에 묶을 수 없다. 그래서 결제와 환불 모두
 * "할 일을 먼저 적는다, 결제 회사를 부른다, 결과를 적는다"의 세 걸음으로 나누고,
 * 중간에 어디서 끊겨도 같은 번호로 다시 불러 이어 갈 수 있게 한다.
 *
 * 한 고객의 결제, 번복, 환불 계산은 고객 행의 잠금으로 줄을 세운다.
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

	/** amount는 결제 한 건 전체의 금액이다. 청구서 여러 장을 한꺼번에 받았을 수 있다. */
	public record Payment(long paymentId, String orderId, BigDecimal amount, String status, String provider,
			String lastError, int attempts, int invoiceCount) {
	}

	/**
	 * 청구서 한 장의 정산 상태.
	 * adjustedTotal은 번복분을 뺀 금액을 다시 한 번 반올림한 값이고, 고객이 최종으로 내야 맞는 돈이다.
	 * paid는 이 청구서 몫으로 받은 돈이다.
	 */
	public record Settlement(long invoiceId, String tenantId, String periodId, BigDecimal invoicedTotal,
			BigDecimal adjustedExact, BigDecimal adjustedTotal, BigDecimal paid, BigDecimal refunded,
			BigDecimal refundPending, Payment payment, List<Adjustment> adjustments, List<Refund> refunds) {
	}

	/** 아직 받지 않은 청구서 한 장과 그 금액. */
	public record Due(long invoiceId, String periodId, BigDecimal amount) {
	}

	/**
	 * 고객 한 명에게 받을 돈.
	 * 받을 돈의 합이 최소 결제 금액에 못 미치면 받지 않고 두었다가 다음 달 청구서와 합쳐 받는다.
	 */
	public record Account(String tenantId, List<Due> due, BigDecimal dueTotal, BigDecimal minimumAmount,
			boolean payable, String notPayableReason, Payment openPayment) {
	}

	/** 화면이 결제창을 여는 데 필요한 것. */
	public record CheckoutResult(String orderId, BigDecimal amount, String orderName, String provider,
			String clientKey, String autoPaymentKey, List<Due> invoices) {
	}

	public static class Rejected extends RuntimeException {

		public Rejected(String message) {
			super(message);
		}
	}

	private static final String OPEN_STATUSES = "('REQUESTED', 'CONFIRMING', 'NEEDS_ATTENTION')";

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final PaymentGateways gateways;

	private final RawArchive archive;

	private final ObjectMapper json;

	private final BigDecimal minimumAmount;

	private final int maxAttempts;

	private final long retryMs;

	private final long newKeyAfterMs;

	@org.springframework.beans.factory.annotation.Autowired
	private org.springframework.beans.factory.ObjectProvider<dev.usagebilling.idle.IdleRest> idleRest;

	private final ScheduledExecutorService retrier = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "settlement-retrier");
		t.setDaemon(true);
		return t;
	});

	public SettlementService(JdbcClient jdbc, TransactionTemplate tx, PaymentGateways gateways, RawArchive archive,
			ObjectMapper json, @Value("${app.payment.minimum-amount}") BigDecimal minimumAmount,
			@Value("${app.refund.max-attempts}") int maxAttempts, @Value("${app.refund.retry-ms}") long retryMs,
			@Value("${app.refund.new-key-after-ms}") long newKeyAfterMs) {
		this.newKeyAfterMs = newKeyAfterMs;
		this.jdbc = jdbc;
		this.tx = tx;
		this.gateways = gateways;
		this.archive = archive;
		this.json = json;
		this.minimumAmount = minimumAmount;
		this.maxAttempts = maxAttempts;
		this.retryMs = retryMs;
		retrier.scheduleWithFixedDelay(this::retryPending, retryMs, retryMs, TimeUnit.MILLISECONDS);
	}

	// ---------- 받을 돈 ----------

	/** 주문이 어느 고객의 것인지. 없는 주문이면 null. */
	public String ownerOfOrder(String orderId) {
		return jdbc.sql("SELECT tenant_id FROM payments WHERE order_id = :o")
			.param("o", orderId)
			.query(String.class)
			.optional()
			.orElse(null);
	}

	public Account account(String tenantId) {
		List<Long> unpaid = jdbc.sql("""
				SELECT i.invoice_id FROM invoices i
				 WHERE i.tenant_id = :tenant
				   AND NOT EXISTS (SELECT 1 FROM payment_invoices pi JOIN payments p USING (payment_id)
				                    WHERE pi.invoice_id = i.invoice_id AND p.status = 'PAID')
				 ORDER BY i.period_id
				""").param("tenant", tenantId).query(Long.class).list();
		List<Due> due = new ArrayList<>();
		BigDecimal total = BigDecimal.ZERO;
		for (long invoiceId : unpaid) {
			Settlement s = settlement(invoiceId);
			if (s.adjustedTotal().signum() > 0) {
				due.add(new Due(invoiceId, s.periodId(), s.adjustedTotal()));
				total = total.add(s.adjustedTotal());
			}
		}
		Payment open = payments("WHERE p.tenant_id = :key AND p.status IN " + OPEN_STATUSES, tenantId).stream()
			.findFirst()
			.orElse(null);
		String reason = null;
		if (open != null && !open.status().equals("REQUESTED")) {
			reason = "앞선 결제의 승인 결과를 확인하는 중입니다";
		}
		else if (total.signum() <= 0) {
			reason = "받을 금액이 없습니다";
		}
		else if (total.compareTo(minimumAmount) < 0) {
			reason = "받을 금액 " + total.toPlainString() + "원이 최소 결제 금액 " + minimumAmount.toPlainString()
					+ "원에 못 미칩니다. 다음 달 청구서와 합쳐 받습니다";
		}
		return new Account(tenantId, due, total, minimumAmount, reason == null, reason, open);
	}

	// ---------- 결제 ----------

	/**
	 * 1걸음. 받을 청구서를 모아 결제할 것을 적고, 화면이 결제창을 여는 데 필요한 것을 돌려준다.
	 * 아직 결제 회사를 부르지 않았고 돈도 움직이지 않았다.
	 */
	public CheckoutResult checkout(String tenantId) {
		CheckoutResult created = tx.execute(s -> {
			lockTenant(tenantId);
			Account account = account(tenantId);
			if (!account.payable()) {
				throw new Rejected(account.notPayableReason());
			}
			// 승인 전인 앞선 결제는 닫는다. 금액이 달라졌을 수 있고, 그 주문 번호로는 더 승인하지 않는다.
			jdbc.sql("UPDATE payments SET status = 'SUPERSEDED' WHERE tenant_id = :tenant AND status = 'REQUESTED'")
				.param("tenant", tenantId)
				.update();
			String orderId = "ub-" + UUID.randomUUID().toString().replace("-", "");
			long paymentId = jdbc.sql("""
					INSERT INTO payments (tenant_id, order_id, amount, status, provider)
					VALUES (:tenant, :order, :amount, 'REQUESTED', :provider)
					RETURNING payment_id
					""")
				.param("tenant", tenantId)
				.param("order", orderId)
				.param("amount", account.dueTotal())
				.param("provider", gateways.active().name())
				.query(Long.class)
				.single();
			for (Due d : account.due()) {
				jdbc.sql("INSERT INTO payment_invoices (payment_id, invoice_id, amount) VALUES (:payment, :invoice, :amount)")
					.param("payment", paymentId)
					.param("invoice", d.invoiceId())
					.param("amount", d.amount())
					.update();
			}
			String orderName = "API 사용료 " + account.due().get(0).periodId()
					+ (account.due().size() > 1 ? " 외 " + (account.due().size() - 1) + "건" : "");
			return new CheckoutResult(orderId, account.dueTotal(), orderName, null, null, null, account.due());
		});
		PaymentGateway.Checkout c = gateways.active().checkout(created.orderId(), created.amount(), created.orderName());
		return new CheckoutResult(created.orderId(), created.amount(), created.orderName(), c.provider(), c.clientKey(),
				c.autoPaymentKey(), created.invoices());
	}

	/**
	 * 2걸음. 고객이 결제창에서 승인한 결제를 확정한다. 여기서 돈이 움직인다.
	 * 확정을 요청하기 직전에 적어 두므로, 응답을 받지 못해도 같은 주문 번호로 다시 물어 이어 간다.
	 * 같은 요청이 두 번 와도 한 번만 받는다.
	 */
	public Account confirm(String orderId, String paymentKey, BigDecimal amount) {
		if (orderId == null || orderId.isBlank() || paymentKey == null || paymentKey.isBlank() || amount == null) {
			throw new Rejected("orderId, paymentKey, amount가 필요합니다");
		}
		String tenantId = tenantOfOrder(orderId);
		Long paymentId = tx.execute(s -> {
			lockTenant(tenantId);
			Object[] p = jdbc.sql("SELECT payment_id, amount, status, provider_payment_key FROM payments WHERE order_id = :order")
				.param("order", orderId)
				.query((rs, n) -> new Object[] { rs.getLong(1), rs.getBigDecimal(2), rs.getString(3), rs.getString(4) })
				.single();
			String status = (String) p[2];
			if (status.equals("PAID")) {
				return null;
			}
			if (status.equals("FAILED") || status.equals("SUPERSEDED")) {
				throw new Rejected("닫힌 결제입니다. 결제를 처음부터 다시 시작해 주세요");
			}
			// 결제창에서 돌아온 금액이 서버가 적어 둔 금액과 같은지 본다. 브라우저를 거친 값은 믿지 않는다.
			if (((BigDecimal) p[1]).compareTo(amount) != 0) {
				throw new Rejected("결제 금액이 주문과 다릅니다");
			}
			if (!status.equals("REQUESTED") && !paymentKey.equals(p[3])) {
				throw new Rejected("이 주문은 다른 결제 번호로 승인하는 중입니다");
			}
			jdbc.sql("""
					UPDATE payments
					   SET status = 'CONFIRMING', provider_payment_key = :key, attempts = attempts + 1,
					       last_attempt_at = now(), last_error = NULL
					 WHERE payment_id = :id
					""").param("key", paymentKey).param("id", (Long) p[0]).update();
			return (Long) p[0];
		});
		if (paymentId != null) {
			callConfirm(paymentId);
		}
		return account(tenantId);
	}

	/** 결제 회사에 확정을 요청하고 결과를 적는다. 트랜잭션 밖에서 부른다. */
	private void callConfirm(long paymentId) {
		Object[] p = jdbc.sql("""
				SELECT order_id, provider_payment_key, amount, tenant_id FROM payments
				 WHERE payment_id = :id AND status IN ('CONFIRMING', 'NEEDS_ATTENTION')
				""")
			.param("id", paymentId)
			.query((rs, n) -> new Object[] { rs.getString(1), rs.getString(2), rs.getBigDecimal(3), rs.getString(4) })
			.optional()
			.orElse(null);
		if (p == null) {
			return;
		}
		try {
			String paymentKey = gateways.active().confirm((String) p[0], (String) p[1], (BigDecimal) p[2]);
			List<Long> refundIds = tx.execute(s -> {
				lockTenant((String) p[3]);
				int updated = jdbc.sql("""
						UPDATE payments
						   SET status = 'PAID', provider_payment_key = :key, completed_at = now(), last_error = NULL
						 WHERE payment_id = :id AND status IN ('CONFIRMING', 'NEEDS_ATTENTION')
						""").param("key", paymentKey).param("id", paymentId).update();
				List<Long> ids = new ArrayList<>();
				if (updated == 0) {
					return ids;
				}
				// 결제창이 떠 있는 사이에 번복이 있었다면 더 받은 만큼을 바로 환불로 넘긴다.
				for (long invoiceId : invoicesOf(paymentId)) {
					Long refundId = requestRefundIfOverpaid(invoiceId);
					if (refundId != null) {
						ids.add(refundId);
					}
				}
				return ids;
			});
			refundIds.forEach(this::attempt);
		}
		catch (PaymentGateway.GatewayException e) {
			if (e.isRetryable()) {
				// 받았는지 알 수 없다. 상태를 그대로 두고 같은 주문 번호로 다시 묻는다.
				// 정해 둔 횟수를 넘으면 사람이 보도록 남긴다. 그동안 이 고객의 새 결제는 시작하지 않는다.
				jdbc.sql("""
						UPDATE payments
						   SET last_error = :error,
						       status = CASE WHEN attempts >= :max THEN 'NEEDS_ATTENTION' ELSE 'CONFIRMING' END
						 WHERE payment_id = :id AND status IN ('CONFIRMING', 'NEEDS_ATTENTION')
						""").param("error", e.getMessage()).param("max", maxAttempts).param("id", paymentId).update();
			}
			else {
				// 결제 회사가 확실히 거절했다. 돈은 움직이지 않았다.
				jdbc.sql("""
						UPDATE payments SET status = 'FAILED', last_error = :error
						 WHERE payment_id = :id AND status IN ('CONFIRMING', 'NEEDS_ATTENTION')
						""").param("error", e.getMessage()).param("id", paymentId).update();
			}
		}
	}

	/** 고객이 결제창에서 승인하지 않았다. 아직 확정을 요청하지 않은 결제만 닫는다. */
	public void fail(String orderId, String reason) {
		String text = reason == null || reason.isBlank() ? "결제창에서 승인되지 않았습니다" : reason;
		jdbc.sql("UPDATE payments SET status = 'FAILED', last_error = :error WHERE order_id = :order AND status = 'REQUESTED'")
			.param("error", text.length() > 300 ? text.substring(0, 300) : text)
			.param("order", orderId)
			.update();
	}

	/** 사람이 확인한 뒤 결제 확정을 다시 묻게 한다. 횟수를 처음부터 다시 센다. */
	public Account retryPaymentByOperator(String orderId) {
		String tenantId = tenantOfOrder(orderId);
		Optional<Long> paymentId = jdbc.sql("""
				UPDATE payments SET status = 'CONFIRMING', attempts = 1, last_attempt_at = now()
				 WHERE order_id = :order AND status = 'NEEDS_ATTENTION'
				RETURNING payment_id
				""").param("order", orderId).query(Long.class).optional();
		paymentId.ifPresent(this::callConfirm);
		return account(tenantId);
	}

	// ---------- 번복 ----------

	/**
	 * 이벤트 하나를 초과 청구로 보고 되돌린다.
	 * 금액은 원본 보관소의 그 이벤트와, 요청 시각의 단가로 다시 계산한다.
	 */
	public Settlement reverse(String eventId, String reason) {
		if (eventId == null || eventId.isBlank()) {
			throw new Rejected("번복할 event_id가 필요합니다");
		}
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
		String usagePeriod = YearMonth.from(completed.atOffset(ZoneOffset.UTC)).toString();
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
			lockTenant(tenantId);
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
			// 결제창을 열어 둔 채 승인 전인 결제는 금액이 달라졌으므로 닫는다. 줄어든 금액으로 다시 시작해야 한다.
			jdbc.sql("UPDATE payments SET status = 'SUPERSEDED' WHERE tenant_id = :tenant AND status = 'REQUESTED'")
				.param("tenant", tenantId)
				.update();
			return requestRefundIfOverpaid(invoiceId);
		});
		if (refundId != null) {
			attempt(refundId);
		}
		return settlement(invoiceId);
	}

	/**
	 * 이 청구서 몫으로 받은 돈이 지금 맞는 청구액보다 많으면 그 차이만큼 환불할 것을 적는다.
	 * 고객 행을 잠근 트랜잭션 안에서만 부른다.
	 * 이미 적어 둔 환불(끝난 것, 진행 중인 것, 사람이 봐야 하는 것)은 모두 돌려준 것으로 친다.
	 * @return 새로 적은 환불의 번호. 환불할 것이 없으면 null
	 */
	private Long requestRefundIfOverpaid(long invoiceId) {
		Settlement now = settlement(invoiceId);
		if (now.payment() == null || !now.payment().status().equals("PAID")) {
			// 아직 받은 돈이 없다. 환불할 것은 없고, 결제할 때 줄어든 금액만 받는다.
			return null;
		}
		BigDecimal due = now.paid().subtract(now.adjustedTotal()).subtract(now.refunded()).subtract(now.refundPending());
		if (due.signum() <= 0) {
			return null;
		}
		// 멱등키는 환불을 적을 때 정한다. 자동으로 몇 번을 다시 불러도 같은 키가 나간다.
		return jdbc.sql("""
				INSERT INTO refunds (invoice_id, payment_id, amount, status, idempotency_key, reference)
				VALUES (:invoice, :payment, :amount, 'REQUESTED', :key, :key)
				RETURNING refund_id
				""")
			.param("invoice", invoiceId)
			.param("payment", now.payment().paymentId())
			.param("amount", due)
			.param("key", UUID.randomUUID().toString())
			.query(Long.class)
			.single();
	}

	// ---------- 환불 ----------

	/** 환불 한 건을 결제 회사에 요청하고 결과를 적는다. 여러 번 불러도 결제 회사는 한 번만 환불한다. */
	public void attempt(long refundId) {
		Object[] row = jdbc.sql("""
				SELECT r.idempotency_key, r.amount, r.status, p.provider_payment_key, r.reference
				  FROM refunds r JOIN payments p USING (payment_id)
				 WHERE r.refund_id = :id
				""")
			.param("id", refundId)
			.query((rs, n) -> new Object[] { rs.getString(1), rs.getBigDecimal(2), rs.getString(3), rs.getString(4),
					rs.getString(5) })
			.optional()
			.orElseThrow(() -> new Rejected("그런 환불이 없습니다"));
		if (row[2].equals("SUCCEEDED")) {
			return;
		}
		try {
			String refundKey = gateways.active()
				.refund((String) row[0], (String) row[3], (BigDecimal) row[1], (String) row[4], "초과 청구 번복");
			jdbc.sql("""
					UPDATE refunds
					   SET status = 'SUCCEEDED', provider_refund_key = :key, attempts = attempts + 1,
					       last_attempt_at = now(), completed_at = now(), last_error = NULL
					 WHERE refund_id = :id AND status <> 'SUCCEEDED'
					""").param("key", refundKey).param("id", refundId).update();
		}
		catch (PaymentGateway.GatewayException e) {
			// 다시 부를 수 있는 실패는 처리됐는데 응답만 못 받았을 수도 있다. 어느 쪽인지 알 수 없으므로 같은 키로 다시 묻는다.
			// 정해 둔 횟수를 넘거나 결제 회사가 확실히 거절하면 사람이 보도록 남긴다. 지우지 않는다.
			jdbc.sql("""
					UPDATE refunds
					   SET attempts = attempts + 1, last_attempt_at = now(), last_error = :error,
					       status = CASE WHEN CAST(:definitive AS boolean) OR attempts + 1 >= :max
					                     THEN 'NEEDS_ATTENTION' ELSE 'FAILED' END
					 WHERE refund_id = :id AND status <> 'SUCCEEDED'
					""")
				.param("error", e.getMessage())
				.param("definitive", !e.isRetryable())
				.param("max", maxAttempts)
				.param("id", refundId)
				.update();
		}
	}

	/**
	 * 사람이 확인한 뒤 다시 시도시킨다. 횟수를 처음부터 다시 센다.
	 *
	 * 먼저 결제 회사 쪽 기록에서 이 환불이 이미 처리됐는지 찾는다. 처리돼 있으면 다시 보내지 않고 끝난 것으로 적는다.
	 * 처리되지 않았고 마지막 시도에서 충분히 시간이 지났으면 새 멱등키로 보낸다. 결제 회사가 같은 멱등키에는
	 * 처음의 실패 응답을 되풀이해 돌려줄 수 있어서, 같은 키로는 영영 끝나지 않을 수 있기 때문이다.
	 * 마지막 시도가 방금이었다면 그 요청이 아직 처리 중일 수 있으므로 키를 바꾸지 않는다.
	 */
	public void retryByOperator(long refundId) {
		Object[] row = jdbc.sql("""
				SELECT r.status, p.provider_payment_key, r.reference
				  FROM refunds r JOIN payments p USING (payment_id)
				 WHERE r.refund_id = :id
				""")
			.param("id", refundId)
			.query((rs, n) -> new Object[] { rs.getString(1), rs.getString(2), rs.getString(3) })
			.optional()
			.orElseThrow(() -> new Rejected("그런 환불이 없습니다"));
		if (!row[0].equals("NEEDS_ATTENTION")) {
			return;
		}
		Optional<String> already;
		try {
			already = gateways.active().findRefund((String) row[1], (String) row[2]);
		}
		catch (PaymentGateway.GatewayException e) {
			throw new Rejected("결제 회사 쪽 기록을 확인하지 못했습니다. 잠시 뒤 다시 시도해 주세요 (" + e.getMessage() + ")");
		}
		if (already.isPresent()) {
			jdbc.sql("""
					UPDATE refunds
					   SET status = 'SUCCEEDED', provider_refund_key = :key, completed_at = now(), last_error = NULL
					 WHERE refund_id = :id AND status = 'NEEDS_ATTENTION'
					""").param("key", already.get()).param("id", refundId).update();
			return;
		}
		jdbc.sql("""
				UPDATE refunds
				   SET status = 'FAILED', attempts = 0,
				       idempotency_key = CASE WHEN last_attempt_at IS NULL
				                                OR last_attempt_at < now() - make_interval(secs => :quiet)
				                              THEN :newKey ELSE idempotency_key END
				 WHERE refund_id = :id AND status = 'NEEDS_ATTENTION'
				""")
			.param("quiet", newKeyAfterMs / 1000.0)
			.param("newKey", UUID.randomUUID().toString())
			.param("id", refundId)
			.update();
		attempt(refundId);
	}

	/**
	 * 끝나지 않은 결제 확정과 환불을 다시 시도한다. 프로그램이 중간에 죽었다 살아나도 여기서 이어진다.
	 * 방금 요청이 나간 것은 건드리지 않도록 마지막 시도에서 재시도 간격이 지난 것만 고른다.
	 */
	private void retryPending() {
		// 쉬는 동안에는 DB에 묻지 않는다. 깨어나면 이어서 한다.
		dev.usagebilling.idle.IdleRest rest = idleRest == null ? null : idleRest.getIfAvailable();
		if (rest != null && rest.resting()) {
			return;
		}
		try {
			double seconds = retryMs / 1000.0;
			List<Long> payments = jdbc.sql("""
					UPDATE payments SET attempts = attempts + 1, last_attempt_at = now()
					 WHERE status = 'CONFIRMING' AND last_attempt_at < now() - make_interval(secs => :seconds)
					RETURNING payment_id
					""").param("seconds", seconds).query(Long.class).list();
			payments.forEach(this::callConfirm);
			List<Long> refunds = jdbc.sql("""
					SELECT refund_id FROM refunds
					 WHERE status IN ('REQUESTED', 'FAILED')
					   AND coalesce(last_attempt_at, requested_at) < now() - make_interval(secs => :seconds)
					 ORDER BY refund_id
					""").param("seconds", seconds).query(Long.class).list();
			refunds.forEach(this::attempt);
		}
		catch (Exception e) {
			log.warn("settlement retry failed: {}", e.toString());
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
		// 이 청구서를 받은 결제. 받은 것이 없으면 진행 중인 결제를 보여 준다.
		Payment payment = payments("""
				JOIN payment_invoices pi USING (payment_id)
				WHERE pi.invoice_id = CAST(:key AS bigint) AND p.status IN ('PAID', 'REQUESTED', 'CONFIRMING', 'NEEDS_ATTENTION')
				""", String.valueOf(invoiceId)).stream().findFirst().orElse(null);
		BigDecimal reversed = adjustments.stream().map(Adjustment::exactAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
		// 번복분을 빼고 처음부터 다시 한 번만 반올림한다. 반올림한 금액끼리 빼지 않는다 (C-11).
		BigDecimal adjustedExact = ((BigDecimal) invoice[2]).subtract(reversed).max(BigDecimal.ZERO);
		BigDecimal adjustedTotal = adjustedExact.setScale(0, RoundingMode.HALF_UP);
		BigDecimal paid = BigDecimal.ZERO;
		if (payment != null && payment.status().equals("PAID")) {
			paid = jdbc.sql("SELECT amount FROM payment_invoices WHERE payment_id = :payment AND invoice_id = :invoice")
				.param("payment", payment.paymentId())
				.param("invoice", invoiceId)
				.query(BigDecimal.class)
				.single();
		}
		BigDecimal refunded = sum(refunds, "SUCCEEDED");
		BigDecimal pending = sum(refunds, "REQUESTED").add(sum(refunds, "FAILED")).add(sum(refunds, "NEEDS_ATTENTION"));
		return new Settlement(invoiceId, (String) invoice[0], (String) invoice[1], (BigDecimal) invoice[3],
				adjustedExact, adjustedTotal, paid, refunded, pending, payment, adjustments, refunds);
	}

	/** 자동 재시도를 다 쓰고도 끝나지 않았거나 결제 회사가 거절해 사람이 봐야 하는 환불. */
	public List<Refund> needingAttention() {
		return refunds("WHERE status = 'NEEDS_ATTENTION' AND :id = :id", 0L);
	}

	/** 여러 번 물어도 받았는지 알 수 없어 사람이 봐야 하는 결제. */
	public List<Payment> paymentsNeedingAttention() {
		return payments("WHERE p.status = 'NEEDS_ATTENTION' AND :key = :key", "");
	}

	/** 받은 결제를 앞에, 그다음 진행 중인 결제를 최근 것부터. */
	private List<Payment> payments(String joinAndWhere, String key) {
		return jdbc.sql("""
				SELECT p.payment_id, p.order_id, p.amount, p.status, p.provider, p.last_error, p.attempts,
				       (SELECT count(*) FROM payment_invoices x WHERE x.payment_id = p.payment_id)
				  FROM payments p %s
				 ORDER BY CASE WHEN p.status = 'PAID' THEN 0 ELSE 1 END, p.payment_id DESC
				""".formatted(joinAndWhere))
			.param("key", key)
			.query((rs, n) -> new Payment(rs.getLong(1), rs.getString(2), rs.getBigDecimal(3), rs.getString(4),
					rs.getString(5), rs.getString(6), rs.getInt(7), rs.getInt(8)))
			.list();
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

	private List<Long> invoicesOf(long paymentId) {
		return jdbc.sql("SELECT invoice_id FROM payment_invoices WHERE payment_id = :id ORDER BY invoice_id")
			.param("id", paymentId)
			.query(Long.class)
			.list();
	}

	private String tenantOfOrder(String orderId) {
		return jdbc.sql("SELECT tenant_id FROM payments WHERE order_id = :order")
			.param("order", orderId)
			.query(String.class)
			.optional()
			.orElseThrow(() -> new Rejected("그런 주문 번호가 없습니다"));
	}

	private long invoiceId(String tenantId, String periodId) {
		return jdbc.sql("SELECT invoice_id FROM invoices WHERE tenant_id = :tenant AND period_id = :period")
			.param("tenant", tenantId)
			.param("period", periodId)
			.query(Long.class)
			.optional()
			.orElseThrow(() -> new Rejected("그런 청구서가 없습니다"));
	}

	/**
	 * 한 고객의 결제, 번복, 환불 계산이 서로 엇갈리지 않게 줄을 세운다.
	 * FOR NO KEY UPDATE라서 이 고객의 사용량을 반영하는 워커는 막지 않는다.
	 */
	private void lockTenant(String tenantId) {
		jdbc.sql("SELECT tenant_id FROM tenants WHERE tenant_id = :id FOR NO KEY UPDATE")
			.param("id", tenantId)
			.query(String.class)
			.optional()
			.orElseThrow(() -> new Rejected("그런 고객이 없습니다"));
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
