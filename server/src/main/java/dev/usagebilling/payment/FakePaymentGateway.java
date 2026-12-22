package dev.usagebilling.payment;

import java.math.BigDecimal;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 가짜 결제 회사. 돈은 움직이지 않고, 받은 돈과 돌려준 돈을 자기 장부(fake_gateway_ledger)에 적어 둔다.
 * 진짜처럼 같은 키의 요청은 한 번만 처리한다. 시연과 시험을 위해 두 가지 사고를 일으킬 수 있다.
 */
@Component
@ConditionalOnProperty(name = "app.payment.provider", havingValue = "fake", matchIfMissing = true)
public class FakePaymentGateway implements PaymentGateway {

	private final JdbcClient jdbc;

	/** 환불 요청을 처리하지 않고 실패로 답한다. */
	private volatile boolean failRefunds;

	/** 다음 환불 한 번은 처리는 하되 응답을 잃어버린 것처럼 실패로 답한다. */
	private volatile boolean loseNextRefundResponse;

	public FakePaymentGateway(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public String name() {
		return "fake";
	}

	@Override
	public synchronized String charge(String idempotencyKey, String orderId, BigDecimal amount, String description) {
		Optional<String> done = resultOf(idempotencyKey);
		if (done.isPresent()) {
			return done.get();
		}
		String paymentKey = "fakepay_" + orderId;
		record(idempotencyKey, "CHARGE", paymentKey, paymentKey, amount);
		return paymentKey;
	}

	@Override
	public synchronized String refund(String idempotencyKey, String paymentKey, BigDecimal amount, String reason) {
		Optional<String> done = resultOf(idempotencyKey);
		if (done.isPresent()) {
			// 이미 처리한 요청이다. 다시 환불하지 않고 처음의 결과를 돌려준다.
			return done.get();
		}
		if (failRefunds) {
			throw new GatewayException("결제 회사가 환불 요청을 받지 않았습니다 (시연용 장애)");
		}
		BigDecimal charged = sum("CHARGE", paymentKey);
		BigDecimal refunded = sum("REFUND", paymentKey);
		if (refunded.add(amount).compareTo(charged) > 0) {
			throw new GatewayException("받은 금액보다 많이 환불할 수 없습니다");
		}
		String refundKey = "fakerefund_" + idempotencyKey;
		record(idempotencyKey, "REFUND", paymentKey, refundKey, amount);
		if (loseNextRefundResponse) {
			loseNextRefundResponse = false;
			throw new GatewayException("환불은 처리됐지만 응답이 돌아오지 않았습니다 (시연용 장애)");
		}
		return refundKey;
	}

	public void setFailRefunds(boolean on) {
		this.failRefunds = on;
	}

	public void loseNextRefundResponse() {
		this.loseNextRefundResponse = true;
	}

	public boolean isFailingRefunds() {
		return failRefunds;
	}

	/** 결제 회사 쪽 장부의 합계. 우리 기록과 맞는지 보는 데 쓴다. */
	public BigDecimal totalCharged() {
		return jdbc.sql("SELECT coalesce(sum(amount), 0) FROM fake_gateway_ledger WHERE kind = 'CHARGE'")
			.query(BigDecimal.class)
			.single();
	}

	public BigDecimal totalRefunded() {
		return jdbc.sql("SELECT coalesce(sum(amount), 0) FROM fake_gateway_ledger WHERE kind = 'REFUND'")
			.query(BigDecimal.class)
			.single();
	}

	private Optional<String> resultOf(String idempotencyKey) {
		return jdbc.sql("SELECT result_key FROM fake_gateway_ledger WHERE idempotency_key = :key")
			.param("key", idempotencyKey)
			.query(String.class)
			.optional();
	}

	private BigDecimal sum(String kind, String paymentKey) {
		return jdbc.sql("""
				SELECT coalesce(sum(amount), 0) FROM fake_gateway_ledger WHERE kind = :kind AND payment_key = :key
				""").param("kind", kind).param("key", paymentKey).query(BigDecimal.class).single();
	}

	private void record(String idempotencyKey, String kind, String paymentKey, String resultKey, BigDecimal amount) {
		jdbc.sql("""
				INSERT INTO fake_gateway_ledger (idempotency_key, kind, payment_key, result_key, amount)
				VALUES (:key, :kind, :payment, :result, :amount)
				""")
			.param("key", idempotencyKey)
			.param("kind", kind)
			.param("payment", paymentKey)
			.param("result", resultKey)
			.param("amount", amount)
			.update();
	}
}
