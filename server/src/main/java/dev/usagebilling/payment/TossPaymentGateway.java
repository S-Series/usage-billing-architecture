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
import java.util.Optional;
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

	/** 토스가 처리 중이거나 잠깐 실패한 것, 그리고 키 설정을 고치면 풀리는 것. 같은 번호로 다시 부른다. */
	private static final Set<String> RETRYABLE_CODES = Set.of("PROVIDER_ERROR", "CARD_PROCESSING_ERROR",
			"FAILED_INTERNAL_SYSTEM_PROCESSING", "FAILED_PAYMENT_INTERNAL_SYSTEM_PROCESSING",
			"FAILED_CARD_COMPANY_RESPONSE", "UNKNOWN_PAYMENT_ERROR", "COMMON_ERROR", "UNKNOWN_ERROR",
			"FAILED_DB_PROCESSING", "FAILED_METHOD_HANDLING_CANCEL", "FAILED_REFUND_PROCESS", "FAILED_PARTIAL_REFUND",
			"IDEMPOTENT_REQUEST_PROCESSING", "ALREADY_PROCESSING_REQUEST", "ALREADY_PROCESSED_PAYMENT",
			"DUPLICATED_REQUEST", "FORBIDDEN_CONSECUTIVE_REQUEST", "UNAUTHORIZED_KEY", "INVALID_API_KEY",
			"INCORRECT_BASIC_AUTH_FORMAT", "API_KEY_ACCESS_DENIED");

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

	/**
	 * 결제 승인. 승인은 결제 번호 하나에 한 번만 되므로 다시 불러도 두 번 받지 않는다.
	 * 승인 요청이 실패로 돌아오거나 응답을 받지 못하면 그것만으로 실패라고 보지 않고, 결제를 조회해 실제 상태로 판단한다.
	 * 멱등키 헤더는 붙이지 않는다. 같은 멱등키에는 처음의 실패 응답이 되풀이될 수 있어, 잠깐의 장애 뒤에 다시 승인하지 못하게 된다.
	 */
	@Override
	public String confirm(String orderId, String paymentKey, BigDecimal amount) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("paymentKey", paymentKey);
		body.put("orderId", orderId);
		// 브라우저에서 돌아온 값이 아니라 서버가 적어 둔 금액을 보낸다.
		body.put("amount", amount.longValueExact());
		Reply reply = send("POST", "/v1/payments/confirm", body, null);
		if (reply.ok() && isConfirmed(reply.body(), orderId, amount)) {
			return reply.body().path("paymentKey").asString();
		}
		Reply found = send("GET", "/v1/payments/" + encode(paymentKey), null, null);
		if (found.ok()) {
			String status = found.body().path("status").asString("");
			if (isConfirmed(found.body(), orderId, amount)) {
				return found.body().path("paymentKey").asString();
			}
			if (CONFIRMED_STATUSES.contains(status)) {
				throw new GatewayException("이 결제 번호는 다른 주문이나 다른 금액으로 승인된 결제입니다", false);
			}
			if (status.equals("ABORTED") || status.equals("EXPIRED")) {
				String code = found.body().path("failure").path("code").asString("");
				throw new GatewayException("결제 승인 실패: " + (code.isEmpty() ? status : code)
						+ (reply.ok() ? "" : " (" + describe(reply) + ")"), false);
			}
			// 아직 승인되지 않았다. 승인 요청이 왜 실패했는지에 따라 다시 부를지 정한다.
			throw failure("결제 승인", reply);
		}
		if (found.transportError() == null && found.status() == 404 && !reply.ok() && reply.transportError() == null
				&& !isRetryable(reply)) {
			// 토스가 승인을 거절했고, 그런 결제도 없다.
			throw failure("결제 승인", reply);
		}
		// 실제 상태를 확인하지 못했다. 받았을 수도 있으므로 실패로 닫지 않고 다시 묻는다.
		throw new GatewayException("결제 승인 결과를 확인하지 못했습니다 (" + describe(reply.ok() ? found : reply) + ")", true);
	}

	/**
	 * 부분 취소. 멱등키 헤더를 붙여 같은 요청이 두 번 처리되지 않게 한다.
	 * 취소 사유 끝에 환불의 참조 번호를 붙여 보낸다. 토스가 취소 건마다 사유를 그대로 돌려주므로,
	 * 응답을 받지 못했을 때 결제를 조회해 이 환불이 처리됐는지 찾을 수 있다.
	 */
	@Override
	public String refund(String idempotencyKey, String paymentKey, BigDecimal amount, String reference, String reason) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("cancelReason", reason + " #" + reference);
		body.put("cancelAmount", amount.longValueExact());
		Reply reply = send("POST", "/v1/payments/" + encode(paymentKey) + "/cancel", body, idempotencyKey);
		if (reply.ok()) {
			Optional<String> key = cancelOf(reply.body(), reference);
			if (key.isPresent()) {
				return key.get();
			}
		}
		// 실패로 돌아왔거나 응답을 받지 못했다. 처리됐을 수도 있으므로 결제를 조회해 본다.
		Optional<String> landed;
		try {
			landed = findRefund(paymentKey, reference);
		}
		catch (GatewayException e) {
			throw new GatewayException("결제 취소 결과를 확인하지 못했습니다 (" + describe(reply) + ")", true);
		}
		if (landed.isPresent()) {
			return landed.get();
		}
		if (reply.ok()) {
			throw new GatewayException("결제 취소 응답에서 이번 취소 건을 찾지 못했습니다", true);
		}
		throw failure("결제 취소", reply);
	}

	@Override
	public Optional<String> findRefund(String paymentKey, String reference) {
		Reply found = send("GET", "/v1/payments/" + encode(paymentKey), null, null);
		if (!found.ok()) {
			throw failure("결제 조회", found);
		}
		return cancelOf(found.body(), reference);
	}

	/** 결제의 취소 건 가운데 이 참조 번호가 사유에 적힌 것. 처리가 끝난 것만 센다. */
	private Optional<String> cancelOf(JsonNode payment, String reference) {
		for (JsonNode cancel : payment.path("cancels")) {
			String status = cancel.path("cancelStatus").asString("DONE");
			String key = cancel.path("transactionKey").asString("");
			if (cancel.path("cancelReason").asString("").endsWith("#" + reference) && status.equals("DONE")
					&& !key.isEmpty()) {
				return Optional.of(key);
			}
		}
		return Optional.empty();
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

	/**
	 * 토스의 오류를 "다시 부를 것"과 "확실한 거절"로 나눈다. 토스 문서에는 이 구분이 없어서 오류 문구를 보고 나눴다.
	 * 응답이 없거나 5xx, 409, 429이거나 잠깐의 장애로 적힌 코드는 다시 부른다. 키 설정 오류도 다시 부르는 쪽에 둔다.
	 * 설정을 고치면 풀리는 문제라서, 결제나 환불을 실패로 닫지 않고 사람이 보게 남기려는 것이다.
	 */
	private GatewayException failure(String what, Reply reply) {
		return new GatewayException(what + " 실패: " + describe(reply), isRetryable(reply));
	}

	private boolean isRetryable(Reply reply) {
		String code = reply.body().path("code").asString("");
		return reply.transportError() != null || reply.status() >= 500 || reply.status() == 409
				|| reply.status() == 429 || reply.status() == 401 || RETRYABLE_CODES.contains(code) || code.isEmpty();
	}

	private String describe(Reply reply) {
		if (reply.transportError() != null) {
			return "응답을 받지 못함, " + reply.transportError();
		}
		String code = reply.body().path("code").asString("");
		String message = reply.body().path("message").asString("");
		return (code.isEmpty() ? "HTTP " + reply.status() : code) + (message.isEmpty() ? "" : ", " + message);
	}

	private static String encode(String pathPart) {
		return URLEncoder.encode(pathPart, StandardCharsets.UTF_8);
	}
}
