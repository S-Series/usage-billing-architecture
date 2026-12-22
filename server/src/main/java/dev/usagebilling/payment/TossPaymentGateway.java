package dev.usagebilling.payment;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 토스페이먼츠. 테스트 키로만 쓴다(TossKeys가 실제 결제 키를 거절한다). 테스트 키로는 실제 돈이 움직이지 않는다.
 *
 * 결제: 브라우저가 클라이언트 키로 결제창을 열고, 고객이 승인하면 토스가 결제 번호(paymentKey)를 화면에 돌려준다.
 *       서버가 그 번호로 결제 승인 API를 불러야 결제가 확정된다.
 * 환불: 결제 취소 API에 취소할 금액을 넣어 부분 취소한다. 멱등키 헤더를 함께 보내 같은 환불이 두 번 나가지 않게 한다.
 *
 * 비밀 키는 Authorization 헤더에만 쓰고, 로그와 오류 문구에는 넣지 않는다.
 */
@Component
public class TossPaymentGateway implements PaymentGateway {

	public static final String NAME = "toss";

	private static final Logger log = LoggerFactory.getLogger(TossPaymentGateway.class);

	/** 토스가 처리 중이거나 잠깐 실패한 것. 같은 번호로 다시 부른다. */
	private static final Set<String> RETRYABLE_CODES = Set.of("PROVIDER_ERROR", "FAILED_INTERNAL_SYSTEM_PROCESSING",
			"FAILED_PAYMENT_INTERNAL_SYSTEM_PROCESSING", "UNKNOWN_PAYMENT_ERROR", "IDEMPOTENT_REQUEST_PROCESSING",
			"FAILED_DB_PROCESSING", "COMMON_ERROR");

	/** 결제가 확정된 뒤의 상태. 일부나 전부를 취소한 뒤에도 확정됐던 결제다. */
	private static final Set<String> CONFIRMED_STATUSES = Set.of("DONE", "PARTIAL_CANCELED", "CANCELED");

	private final TossKeys keys;

	private final ObjectMapper json;

	private final String baseUrl;

	private final Duration timeout;

	private final HttpClient http;

	public TossPaymentGateway(TossKeys keys, ObjectMapper json, @Value("${app.toss.base-url}") String baseUrl,
			@Value("${app.toss.timeout-ms}") long timeoutMs) {
		this.keys = keys;
		this.json = json;
		this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
		this.timeout = Duration.ofMillis(timeoutMs);
		this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
	}

	@Override
	public String name() {
		return NAME;
	}

	@Override
	public Checkout checkout(String orderId, BigDecimal amount, String orderName) {
		// 클라이언트 키는 브라우저에서 쓰라고 있는 공개 키다.
		return new Checkout(NAME, keys.clientKey(), null);
	}

	@Override
	public String confirm(String orderId, String paymentKey, BigDecimal amount) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("paymentKey", paymentKey);
		body.put("orderId", orderId);
		body.put("amount", amount.longValueExact());
		Reply reply = send("POST", "/v1/payments/confirm", body, null);
		if (reply.ok() && isConfirmed(reply.body(), orderId, amount)) {
			return reply.body().path("paymentKey").asString();
		}
		// 승인 요청이 실패로 돌아왔다. 앞선 요청이 실제로는 처리됐을 수 있으므로(응답 유실, 이미 처리된 결제)
		// 결제를 조회해 실제 상태로 판단한다.
		Reply found = send("GET", "/v1/payments/" + encode(paymentKey), null, null);
		if (found.ok() && isConfirmed(found.body(), orderId, amount)) {
			return found.body().path("paymentKey").asString();
		}
		throw failure("결제 승인", reply);
	}

	@Override
	public String refund(String idempotencyKey, String paymentKey, BigDecimal amount, String reason) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("cancelReason", reason);
		body.put("cancelAmount", amount.longValueExact());
		Reply reply = send("POST", "/v1/payments/" + encode(paymentKey) + "/cancel", body, idempotencyKey);
		if (!reply.ok()) {
			throw failure("결제 취소", reply);
		}
		// 부분 취소를 할 때마다 cancels 배열에 한 건씩 쌓인다. 이번 요청의 것은 금액이 같은 가장 마지막 것이다.
		JsonNode cancels = reply.body().path("cancels");
		String transactionKey = null;
		for (JsonNode cancel : cancels) {
			if (cancel.path("cancelAmount").decimalValue().compareTo(amount) == 0) {
				transactionKey = cancel.path("transactionKey").asString();
			}
		}
		if (transactionKey == null || transactionKey.isBlank()) {
			throw new GatewayException("결제 취소 응답에서 이번 취소 건을 찾지 못했습니다", true);
		}
		return transactionKey;
	}

	private boolean isConfirmed(JsonNode payment, String orderId, BigDecimal amount) {
		return CONFIRMED_STATUSES.contains(payment.path("status").asString(""))
				&& orderId.equals(payment.path("orderId").asString(""))
				&& payment.path("totalAmount").isNumber()
				&& payment.path("totalAmount").decimalValue().compareTo(amount) == 0;
	}

	private record Reply(int status, JsonNode body, String transportError) {

		boolean ok() {
			return transportError == null && status == 200;
		}
	}

	private Reply send(String method, String path, Map<String, Object> body, String idempotencyKey) {
		if (!keys.usable()) {
			throw new GatewayException("토스 테스트 키가 없습니다", false);
		}
		String basic = Base64.getEncoder().encodeToString((keys.secretKey() + ":").getBytes(StandardCharsets.UTF_8));
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
			.timeout(timeout)
			.header("Authorization", "Basic " + basic)
			.header("Content-Type", "application/json");
		if (idempotencyKey != null) {
			request.header("Idempotency-Key", idempotencyKey);
		}
		request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
				: HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8));
		try {
			HttpResponse<String> response = http.send(request.build(),
					HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			JsonNode parsed;
			try {
				parsed = json.readTree(response.body());
			}
			catch (RuntimeException e) {
				parsed = json.createObjectNode();
			}
			if (response.statusCode() != 200) {
				// 키와 헤더는 적지 않는다. 경로의 결제 번호도 적지 않는다.
				log.warn("toss {} {} -> {} {}", method, path.replaceAll("/payments/[^/]+", "/payments/*"),
						response.statusCode(), parsed.path("code").asString(""));
			}
			return new Reply(response.statusCode(), parsed, null);
		}
		catch (IOException e) {
			return new Reply(0, json.createObjectNode(), e.getClass().getSimpleName());
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return new Reply(0, json.createObjectNode(), "interrupted");
		}
	}

	/** 토스의 오류를 "다시 부를 것"과 "확실한 거절"로 나눈다. 모르는 것은 다시 부르는 쪽에 둔다(돈이 걸린 일이라). */
	private GatewayException failure(String what, Reply reply) {
		if (reply.transportError() != null) {
			return new GatewayException(what + " 응답을 받지 못했습니다 (" + reply.transportError() + ")", true);
		}
		String code = reply.body().path("code").asString("");
		String message = reply.body().path("message").asString("");
		boolean retryable = reply.status() >= 500 || reply.status() == 409 || reply.status() == 429
				|| RETRYABLE_CODES.contains(code) || code.isEmpty();
		return new GatewayException(what + " 실패: " + (code.isEmpty() ? "HTTP " + reply.status() : code)
				+ (message.isEmpty() ? "" : " (" + message + ")"), retryable);
	}

	private static String encode(String pathPart) {
		return URLEncoder.encode(pathPart, StandardCharsets.UTF_8);
	}
}
