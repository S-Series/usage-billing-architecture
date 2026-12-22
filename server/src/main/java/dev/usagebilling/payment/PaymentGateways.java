package dev.usagebilling.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 지금 쓰는 결제 회사를 고른다.
 * APP_PAYMENT_PROVIDER=auto(기본)이면 토스 테스트 키가 들어 있을 때 토스페이먼츠, 아니면 가짜 결제다.
 * fake나 toss로 못 박을 수도 있다. toss인데 쓸 수 있는 키가 없으면 서버가 뜨지 않는다.
 */
@Component
public class PaymentGateways {

	private static final Logger log = LoggerFactory.getLogger(PaymentGateways.class);

	private final PaymentGateway active;

	private final TossKeys keys;

	public PaymentGateways(@Value("${app.payment.provider}") String provider, TossKeys keys, FakePaymentGateway fake,
			TossPaymentGateway toss) {
		this.keys = keys;
		this.active = switch (provider) {
			case "fake" -> fake;
			case "toss" -> {
				if (!keys.usable()) {
					throw new IllegalStateException(
							"APP_PAYMENT_PROVIDER=toss 인데 쓸 수 있는 토스 테스트 키가 없습니다 (키 상태: " + keys.state() + ")");
				}
				yield toss;
			}
			case "auto" -> keys.usable() ? toss : fake;
			default -> throw new IllegalStateException("APP_PAYMENT_PROVIDER는 auto, fake, toss 가운데 하나여야 합니다");
		};
		// 키 값은 적지 않는다. 어느 결제 회사로 떴는지와 키가 있는지만 적는다.
		log.info("payment gateway: {} (toss keys: {})", active.name(), keys.state());
	}

	public PaymentGateway active() {
		return active;
	}

	public TossKeys.State tossKeyState() {
		return keys.state();
	}
}
