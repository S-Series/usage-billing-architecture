package dev.usagebilling.payment;

import java.math.BigDecimal;

/**
 * 결제 회사. 실제 돈이 오가는 바깥 시스템이라 DB 트랜잭션에 묶을 수 없다.
 * 그래서 부르는 쪽이 같은 일을 가리키는 번호(주문 번호, 멱등키)를 함께 보낸다.
 * 응답을 받지 못해 같은 번호로 다시 불러도 결제 회사는 한 번만 처리하고 처음의 결과를 돌려줘야 한다.
 *
 * 결제는 두 걸음이다. 고객이 결제창에서 승인하면 결제 회사가 결제 번호를 주고(아직 돈은 움직이지 않음),
 * 서버가 그 번호로 승인을 확정해야 돈이 움직인다.
 */
public interface PaymentGateway {

	String name();

	/**
	 * 브라우저가 결제창을 여는 데 필요한 것.
	 * @param clientKey 결제창을 여는 공개 키. 결제창이 없는 결제 회사는 null
	 * @param autoPaymentKey 결제창 없이 바로 확정할 수 있는 결제 회사가 주는 결제 번호. 결제창이 있으면 null
	 */
	record Checkout(String provider, String clientKey, String autoPaymentKey) {
	}

	/** 결제 회사를 부르지 않는다. 화면에 넘길 정보만 만든다. */
	Checkout checkout(String orderId, BigDecimal amount, String orderName);

	/**
	 * 결제를 확정한다. 같은 주문 번호와 결제 번호로 다시 불러도 한 번만 받는다.
	 * @return 결제 회사가 붙인 결제 번호
	 */
	String confirm(String orderId, String paymentKey, BigDecimal amount);

	/**
	 * 받은 돈의 일부를 돌려준다. 같은 멱등키로 다시 불러도 한 번만 환불한다.
	 * @param reference 이 환불의 바뀌지 않는 참조 번호. 결제 회사 쪽 기록에 함께 남겨, 나중에 그 기록에서 찾을 수 있게 한다
	 * @return 결제 회사가 붙인 환불 번호
	 */
	String refund(String idempotencyKey, String paymentKey, BigDecimal amount, String reference, String reason);

	/**
	 * 이 참조 번호의 환불이 결제 회사 쪽에 처리돼 있으면 그 환불 번호를 돌려준다.
	 * 응답을 받지 못한 환불을 새 멱등키로 다시 보내기 전에, 이미 처리된 것이 아닌지 확인하는 데 쓴다.
	 */
	java.util.Optional<String> findRefund(String paymentKey, String reference);

	/**
	 * 결제 회사가 처리하지 못했다.
	 * retryable이 true이면 처리됐는지 알 수 없거나 잠깐의 장애다. 같은 번호로 다시 불러야 한다.
	 * false이면 결제 회사가 확실히 거절했다. 다시 불러도 같은 답이므로 사람이 봐야 한다.
	 */
	class GatewayException extends RuntimeException {

		private final boolean retryable;

		public GatewayException(String message, boolean retryable) {
			super(message);
			this.retryable = retryable;
		}

		public boolean isRetryable() {
			return retryable;
		}
	}
}
