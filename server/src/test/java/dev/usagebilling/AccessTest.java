package dev.usagebilling;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 권한. 잠긴 상태(기본)에서 방문자, 체험 고객, 운영자가 각자 할 수 있는 일만 하고 나머지는 서버가 거절하는지 본다.
 * 화면이 버튼을 숨기는 것과 무관하게, 주소를 직접 불러도 막혀야 한다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "app.demo.enabled=true", "spring.application.name=access-test", "app.auth.mode=locked", "app.payment.minimum-amount=1",
				"app.auth.operator-password=" + AccessTest.PASSWORD, "app.auth.ingest-key=" + AccessTest.INGEST_KEY })
class AccessTest {

	static final String PASSWORD = "test-only-operator-password";
	static final String INGEST_KEY = "test-only-ingest-key";

	@Value("${local.server.port}")
	int port;

	@Autowired
	ObjectMapper json;

	final HttpClient http = HttpClient.newHttpClient();
	final String visitor = UUID.randomUUID().toString();

	@Test
	void eachRoleCanDoOnlyItsOwnThings() throws Exception {
		// ---- 방문자: 보기는 된다 ----
		assertThat(call("GET", "/v1/ping", null, null).statusCode()).isEqualTo(200);
		assertThat(call("GET", "/v1/overview", null, null).statusCode()).isEqualTo(200);
		assertThat(json.readTree(call("GET", "/v1/auth/me", null, null).body()).path("role").asString())
			.isEqualTo("VISITOR");

		// ---- 방문자: 운영자의 일은 주소를 직접 불러도 거절 ----
		for (String path : new String[] { "/v1/demo/reset", "/v1/demo/bulk/clear", "/v1/periods/2026-01/close",
				"/v1/reversals", "/v1/demo/wrong-charge", "/v1/demo/tenant-b", "/v1/demo/late-event",
				"/v1/demo/double-charge", "/v1/payments/any-order/retry", "/v1/refunds/1/retry",
				"/v1/demo/gateway/lose-next-confirm-response" }) {
			assertThat(call("POST", path, "{}", null).statusCode()).as(path).isEqualTo(403);
		}
		assertThat(call("GET", "/v1/payments/attention", null, null).statusCode()).isEqualTo(403);
		// 표에 없는 주소는 있든 없든 거절이 기본이다.
		assertThat(call("POST", "/v1/some/new/address", "{}", null).statusCode()).isEqualTo(403);
		assertThat(call("GET", "/v1/some/new/address", null, null).statusCode()).isEqualTo(403);

		// ---- 사용량 접수: 키 없이는 아무 고객으로도 넣을 수 없다 ----
		String event = "{\"event_id\":\"" + UUID.randomUUID() + "\",\"tenant_id\":\"tenant_A\"}";
		assertThat(call("POST", "/v1/events", event, null).statusCode()).isEqualTo(401);
		assertThat(send("POST", "/v1/events", event, "X-Api-Key", "wrong-key").statusCode()).isEqualTo(401);
		// 키가 맞으면 문은 지난다. 내용이 모자라 400 이 나오는 것은 접수 쪽의 검사다.
		assertThat(send("POST", "/v1/events", event, "X-Api-Key", INGEST_KEY).statusCode()).isNotIn(401, 403);

		// ---- 방문자의 시연: 한 번에 한 방문자, 건수 한도 ----
		assertThat(send("POST", "/v1/demo/answer-table", "", "X-Nothing", "x").statusCode()).isEqualTo(429);
		assertThat(send("POST", "/v1/demo/answer-table", "", "X-Visitor", visitor).statusCode()).isEqualTo(200);
		HttpResponse<String> other = send("POST", "/v1/demo/answer-table", "", "X-Visitor", "another-visitor");
		assertThat(other.statusCode()).isEqualTo(429);
		assertThat(other.body()).contains("다른 방문자");
		HttpResponse<String> tooMany = send("POST", "/v1/demo/bulk", "{\"count\":100000}", "X-Visitor", visitor);
		assertThat(tooMany.statusCode()).isEqualTo(429);
		assertThat(tooMany.body()).contains("20000건까지");

		// ---- 운영자: 비밀번호로 들어온다 ----
		assertThat(call("POST", "/v1/auth/operator", "{\"password\":\"wrong\"}", null).statusCode()).isEqualTo(401);
		String operator = json
			.readTree(call("POST", "/v1/auth/operator", "{\"password\":\"" + PASSWORD + "\"}", null).body())
			.path("token")
			.asString();
		assertThat(operator).isNotBlank();
		assertThat(call("POST", "/v1/demo/tenant-b", "", operator).statusCode()).isEqualTo(200);
		waitFor("caught up", () -> {
			JsonNode o = json.readTree(call("GET", "/v1/overview", null, null).body());
			return o.path("queue").path("waiting").asLong() == 0 && o.path("archive").path("behind").asLong() == 0
					&& o.path("queue").path("accepted").asLong() == 12;
		});
		assertThat(call("POST", "/v1/periods/2026-01/close", "", operator).statusCode()).isEqualTo(200);

		// ---- 체험 고객: 자기 것만 ----
		assertThat(call("GET", "/v1/portal/tenant_A", null, null).statusCode()).isEqualTo(401);
		assertThat(call("POST", "/v1/tenants/tenant_A/checkout", "", null).statusCode()).isEqualTo(401);
		assertThat(call("POST", "/v1/portal/enter", "{\"tenantId\":\"no_such\"}", null).statusCode()).isEqualTo(404);
		String a = enter("tenant_A");
		String b = enter("tenant_B");
		assertThat(call("GET", "/v1/portal/tenant_A", null, a).statusCode()).isEqualTo(200);
		assertThat(call("GET", "/v1/tenants/tenant_A/account", null, a).statusCode()).isEqualTo(200);
		// 주소의 고객 ID를 바꿔도 거절된다.
		assertThat(call("GET", "/v1/portal/tenant_B", null, a).statusCode()).isEqualTo(403);
		assertThat(call("GET", "/v1/tenants/tenant_B/account", null, a).statusCode()).isEqualTo(403);
		assertThat(call("GET", "/v1/invoices/tenant_B/2026-01", null, a).statusCode()).isEqualTo(403);
		assertThat(call("POST", "/v1/tenants/tenant_B/checkout", "", a).statusCode()).isEqualTo(403);
		// 체험 고객은 운영자의 일을 할 수 없다.
		assertThat(call("POST", "/v1/demo/reset", "", a).statusCode()).isEqualTo(403);
		assertThat(call("POST", "/v1/reversals", "{}", a).statusCode()).isEqualTo(403);

		// 결제 확정도 자기 주문만. A의 주문을 B가 확정하려 하면 거절되고, A는 된다.
		HttpResponse<String> opened = call("POST", "/v1/tenants/tenant_A/checkout", "", a);
		assertThat(opened.statusCode()).as(opened.body()).isEqualTo(200);
		JsonNode checkout = json.readTree(opened.body());
		String order = checkout.path("orderId").asString();
		String confirm = "{\"orderId\":\"" + order + "\",\"paymentKey\":\"" + checkout.path("autoPaymentKey").asString()
				+ "\",\"amount\":" + checkout.path("amount").asLong() + "}";
		assertThat(call("POST", "/v1/payments/confirm", confirm, null).statusCode()).isEqualTo(401);
		assertThat(call("POST", "/v1/payments/confirm", confirm, b).statusCode()).isEqualTo(403);
		assertThat(call("POST", "/v1/payments/fail", "{\"orderId\":\"" + order + "\",\"code\":\"X\",\"message\":\"x\"}", b)
			.statusCode()).isEqualTo(403);
		HttpResponse<String> confirmed = call("POST", "/v1/payments/confirm", confirm, a);
		assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);

		// ---- 입장권을 고쳐 쓰면 거절 ----
		String forged = a.substring(0, a.length() - 2) + (a.endsWith("AA") ? "BB" : "AA");
		assertThat(call("GET", "/v1/portal/tenant_A", null, forged).statusCode()).isEqualTo(401);
		assertThat(call("POST", "/v1/demo/reset", "", "OPERATOR.x").statusCode()).isEqualTo(401);

		// ---- 운영자는 모두 한다 ----
		assertThat(call("GET", "/v1/portal/tenant_B", null, operator).statusCode()).isEqualTo(200);
		assertThat(call("POST", "/v1/demo/reset", "", operator).statusCode()).isEqualTo(200);

		// ---- 비밀번호를 연속으로 틀리면 잠깐 막는다. 막힌 동안에는 맞는 비밀번호도 받지 않는다 ----
		for (int i = 0; i < 5; i++) {
			assertThat(call("POST", "/v1/auth/operator", "{\"password\":\"guess-" + i + "\"}", null).statusCode())
				.isEqualTo(401);
		}
		assertThat(call("POST", "/v1/auth/operator", "{\"password\":\"" + PASSWORD + "\"}", null).statusCode())
			.isEqualTo(429);
	}

	private String enter(String tenantId) throws Exception {
		HttpResponse<String> response = call("POST", "/v1/portal/enter", "{\"tenantId\":\"" + tenantId + "\"}", null);
		assertThat(response.statusCode()).isEqualTo(200);
		return json.readTree(response.body()).path("token").asString();
	}

	private interface Check {

		boolean ok() throws Exception;
	}

	private void waitFor(String what, Check check) throws Exception {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (!check.ok()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("not reached: " + what);
			}
			Thread.sleep(100);
		}
	}

	private HttpResponse<String> call(String method, String path, String body, String token) throws Exception {
		return token == null ? send(method, path, body, "X-Nothing", "x")
				: send(method, path, body, "Authorization", "Bearer " + token);
	}

	private HttpResponse<String> send(String method, String path, String body, String header, String value)
			throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Content-Type", "application/json")
			.header(header, value);
		request = "GET".equals(method) ? request.GET()
				: request.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
		return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}
}
