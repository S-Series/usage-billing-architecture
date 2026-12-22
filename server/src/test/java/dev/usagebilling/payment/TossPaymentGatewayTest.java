package dev.usagebilling.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.json.JsonMapper;

/**
 * 토스 연동 코드를 토스 문서에 적힌 요청과 응답 모양을 흉내 낸 서버에 붙여 본다.
 * 실제 토스가 그렇게 답하는지는 이 시험으로 알 수 없다.
 */
class TossPaymentGatewayTest {

	record Seen(String method, String path, String authorization, String idempotencyKey, String body) {
	}

	record Answer(int status, String body) {
	}

	static final String SECRET = "test_sk_UNITTESTSECRET";

	HttpServer server;

	final List<Seen> seen = new ArrayList<>();

	Function<Seen, Answer> answers;

	TossPaymentGateway gateway;

	@BeforeEach
	void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			Seen request = new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
					exchange.getRequestHeaders().getFirst("Authorization"),
					exchange.getRequestHeaders().getFirst("Idempotency-Key"),
					new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			seen.add(request);
			Answer answer = answers.apply(request);
			byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(answer.status(), bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();
		gateway = new TossPaymentGateway(new TossKeys("test_ck_UNITTEST", SECRET), JsonMapper.builder().build(),
				"http://127.0.0.1:" + server.getAddress().getPort(), 3000);
	}

	@AfterEach
	void stop() {
		server.stop(0);
	}

	static String payment(String status, String cancels) {
		return "{\"paymentKey\":\"pk_1\",\"orderId\":\"ub-order-0001\",\"status\":\"" + status
				+ "\",\"totalAmount\":158,\"balanceAmount\":158,\"newField\":true,\"cancels\":" + cancels + "}";
	}

	@Test
	void confirmSendsBasicAuthAndTheServerSideAmount() {
		answers = r -> new Answer(200, payment("DONE", "null"));
		assertThat(gateway.confirm("ub-order-0001", "pk_1", new BigDecimal("158"))).isEqualTo("pk_1");
		Seen request = seen.get(0);
		assertThat(request.method()).isEqualTo("POST");
		assertThat(request.path()).isEqualTo("/v1/payments/confirm");
		assertThat(request.authorization()).isEqualTo(
				"Basic " + Base64.getEncoder().encodeToString((SECRET + ":").getBytes(StandardCharsets.UTF_8)));
		assertThat(request.body()).contains("\"paymentKey\":\"pk_1\"", "\"orderId\":\"ub-order-0001\"", "\"amount\":158");
	}

	@Test
	void confirmThatFailedButWasActuallyApprovedCountsAsPaid() {
		// 앞선 요청이 처리됐는데 응답만 잃어버린 경우. 다시 승인하면 토스는 이미 처리된 결제라고 답한다.
		answers = r -> r.method().equals("POST")
				? new Answer(400, "{\"code\":\"ALREADY_PROCESSED_PAYMENT\",\"message\":\"이미 처리된 결제 입니다.\"}")
				: new Answer(200, payment("DONE", "null"));
		assertThat(gateway.confirm("ub-order-0001", "pk_1", new BigDecimal("158"))).isEqualTo("pk_1");
		assertThat(seen.get(1).path()).isEqualTo("/v1/payments/pk_1");
	}

	@Test
	void confirmRejectionIsDefinitiveOnlyWhenTheLookupAgrees() {
		answers = r -> r.method().equals("POST")
				? new Answer(403, "{\"code\":\"REJECT_CARD_COMPANY\",\"message\":\"결제 승인이 거절되었습니다\"}")
				: new Answer(200, payment("ABORTED", "null"));
		assertThatThrownBy(() -> gateway.confirm("ub-order-0001", "pk_1", new BigDecimal("158")))
			.isInstanceOfSatisfying(PaymentGateway.GatewayException.class, e -> {
				assertThat(e.isRetryable()).isFalse();
				assertThat(e.getMessage()).contains("REJECT_CARD_COMPANY").doesNotContain(SECRET);
			});
	}

	@Test
	void confirmWithUnknownOutcomeIsRetried() {
		// 승인 요청도 조회도 실패했다. 받았는지 알 수 없으므로 실패로 닫지 않는다.
		answers = r -> new Answer(500, "{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\",\"message\":\"잠시 후 다시\"}");
		assertThatThrownBy(() -> gateway.confirm("ub-order-0001", "pk_1", new BigDecimal("158")))
			.isInstanceOfSatisfying(PaymentGateway.GatewayException.class, e -> assertThat(e.isRetryable()).isTrue());
	}

	@Test
	void confirmedPaymentOfAnotherAmountIsRefused() {
		answers = r -> new Answer(200, payment("DONE", "null"));
		assertThatThrownBy(() -> gateway.confirm("ub-order-0001", "pk_1", new BigDecimal("100")))
			.isInstanceOfSatisfying(PaymentGateway.GatewayException.class, e -> assertThat(e.isRetryable()).isFalse());
	}

	@Test
	void refundSendsTheIdempotencyKeyAndFindsItsOwnCancel() {
		String cancels = "[{\"cancelAmount\":8,\"cancelReason\":\"초과 청구 번복 #ref-other\",\"transactionKey\":\"tx_other\",\"cancelStatus\":\"DONE\"},"
				+ "{\"cancelAmount\":8,\"cancelReason\":\"초과 청구 번복 #ref-1\",\"transactionKey\":\"tx_mine\",\"cancelStatus\":\"DONE\"}]";
		answers = r -> new Answer(200, payment("PARTIAL_CANCELED", cancels));
		assertThat(gateway.refund("idem-1", "pk_1", new BigDecimal("8"), "ref-1", "초과 청구 번복")).isEqualTo("tx_mine");
		Seen request = seen.get(0);
		assertThat(request.path()).isEqualTo("/v1/payments/pk_1/cancel");
		assertThat(request.idempotencyKey()).isEqualTo("idem-1");
		assertThat(request.body()).contains("\"cancelAmount\":8", "#ref-1");
	}

	@Test
	void refundWhoseResponseWasLostIsFoundByLookup() {
		String cancels = "[{\"cancelAmount\":8,\"cancelReason\":\"초과 청구 번복 #ref-1\",\"transactionKey\":\"tx_mine\",\"cancelStatus\":\"DONE\"}]";
		answers = r -> r.method().equals("POST") ? new Answer(500, "{\"code\":\"COMMON_ERROR\",\"message\":\"x\"}")
				: new Answer(200, payment("PARTIAL_CANCELED", cancels));
		assertThat(gateway.refund("idem-1", "pk_1", new BigDecimal("8"), "ref-1", "초과 청구 번복")).isEqualTo("tx_mine");
	}

	@Test
	void refundRejectionAndTemporaryFailureAreToldApart() {
		answers = r -> r.method().equals("POST")
				? new Answer(403, "{\"code\":\"NOT_CANCELABLE_AMOUNT\",\"message\":\"취소 할 수 없는 금액\"}")
				: new Answer(200, payment("DONE", "null"));
		assertThatThrownBy(() -> gateway.refund("idem-1", "pk_1", new BigDecimal("8"), "ref-1", "초과 청구 번복"))
			.isInstanceOfSatisfying(PaymentGateway.GatewayException.class, e -> assertThat(e.isRetryable()).isFalse());
		answers = r -> r.method().equals("POST")
				? new Answer(400, "{\"code\":\"PROVIDER_ERROR\",\"message\":\"일시적인 오류\"}")
				: new Answer(200, payment("DONE", "null"));
		assertThatThrownBy(() -> gateway.refund("idem-1", "pk_1", new BigDecimal("8"), "ref-1", "초과 청구 번복"))
			.isInstanceOfSatisfying(PaymentGateway.GatewayException.class, e -> assertThat(e.isRetryable()).isTrue());
		assertThat(gateway.findRefund("pk_1", "ref-1")).isEmpty();
	}
}
