package dev.usagebilling.payment;

import java.math.BigDecimal;

/**
 * 결제 회사. 실제 돈이 오가는 바깥 시스템이라 DB 트랜잭션에 묶을 수 없다.
 * 그래서 부르는 쪽이 같은 일을 가리키는 키(idempotencyKey)를 함께 보낸다.
 * 응답을 받지 못해 같은 키로 다시 불러도 결제 회사는 한 번만 처리하고 처음의 결과를 돌려줘야 한다.
 */
public interface PaymentGateway {

	String name();

	/** @return 결제 회사가 붙인 결제 번호 */
	String charge(String idempotencyKey, String orderId, BigDecimal amount, String description);

	/** @return 결제 회사가 붙인 환불 번호 */
	String refund(String idempotencyKey, String paymentKey, BigDecimal amount, String reason);

	/** 결제 회사가 처리하지 못했다. 다시 시도할 수 있다. */
	class GatewayException extends RuntimeException {

		public GatewayException(String message) {
			super(message);
		}
	}
}
