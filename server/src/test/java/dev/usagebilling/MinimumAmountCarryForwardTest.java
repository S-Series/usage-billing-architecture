package dev.usagebilling;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.usagebilling.payment.FakePaymentGateway;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 최소 결제 금액과 합쳐 받기 (V-10).
 * 받을 돈이 최소 결제 금액(100원)에 못 미치면 청구서는 그대로 두고 받지 않는다.
 * 다음 달 청구서와 합친 금액이 최소 금액을 넘으면 한 번의 결제로 함께 받는다.
 * 결제는 "결제할 것 적기, 확정 요청" 두 걸음이고, 확정 응답을 잃어도 한 번만 받는다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "app.demo.enabled=true", "spring.application.name=minimum-amount-test",
				"app.refund.retry-ms=300", "app.refund.max-attempts=3" })
class MinimumAmountCarryForwardTest {

	@Value("${local.server.port}")
	int port;

	@Autowired
	ObjectMapper json;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	FakePaymentGateway gateway;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void smallInvoicesAreCarriedAndPaidTogether() throws Exception {
		post("/v1/demo/answer-table", "", 200);
		post("/v1/demo/tenant-b", "", 200);
		waitFor("caught up", () -> {
			JsonNode o = get("/v1/overview");
			return o.path("queue").path("waiting").asLong() == 0 && o.path("archive").path("behind").asLong() == 0
					&& o.path("queue").path("accepted").asLong() == 12;
		});

		// 1. 1월 마감. 고객 B의 1월 청구서는 64.4, 64원이다. 최소 결제 금액 100원에 못 미쳐 받지 않는다.
		post("/v1/periods/2026-01/close", "", 200);
		assertThat(get("/v1/invoices/tenant_B/2026-01").path("totalAmount").asInt()).isEqualTo(64);
		JsonNode january = get("/v1/tenants/tenant_B/account");
		assertThat(january.path("dueTotal").asInt()).isEqualTo(64);
		assertThat(january.path("payable").asBoolean()).isFalse();
		assertThat(post("/v1/tenants/tenant_B/checkout", "", 409).path("error").asString()).contains("최소 결제 금액");
		assertThat(gateway.totalCharged()).isEqualByComparingTo("0");

		// 2. 2월 마감. 2월 청구서도 94.2, 94원으로 혼자서는 못 미치지만 1월과 합치면 158원이다.
		post("/v1/periods/2026-02/close", "", 200);
		assertThat(get("/v1/invoices/tenant_B/2026-02").path("totalAmount").asInt()).isEqualTo(94);
		JsonNode both = get("/v1/tenants/tenant_B/account");
		assertThat(both.path("dueTotal").asInt()).isEqualTo(158);
		assertThat(both.path("payable").asBoolean()).isTrue();

		// 3. 결제를 시작했다가 다시 시작하면 앞의 주문은 닫힌다. 닫힌 주문으로는 확정되지 않는다.
		JsonNode abandoned = post("/v1/tenants/tenant_B/checkout", "", 200);
		JsonNode checkout = post("/v1/tenants/tenant_B/checkout", "", 200);
		assertThat(checkout.path("amount").asInt()).isEqualTo(158);
		assertThat(checkout.path("invoices")).hasSize(2);
		assertThat(checkout.path("provider").asString()).isEqualTo("fake");
		assertThat(confirm(abandoned, 158, 409).path("error").asString()).contains("닫힌 결제");

		// 4. 브라우저를 거쳐 온 금액이 주문과 다르면 확정하지 않는다.
		assertThat(confirm(checkout, 100, 409).path("error").asString()).contains("금액이 주문과 다릅니다");
		assertThat(gateway.totalCharged()).isEqualByComparingTo("0");

		// 5. 결제 회사가 확정은 했는데 응답을 잃어버린다. 같은 주문 번호로 다시 물어 한 번만 받은 것을 확인한다.
		gateway.loseNextConfirmResponse();
		JsonNode unknown = confirm(checkout, 158, 200);
		assertThat(unknown.path("openPayment").path("status").asString()).isEqualTo("CONFIRMING");
		// 결과를 모르는 동안에는 이 고객의 새 결제를 시작하지 않는다.
		assertThat(post("/v1/tenants/tenant_B/checkout", "", 409).path("error").asString()).contains("확인하는 중");
		waitFor("lost confirm recovered", () -> get("/v1/invoices/tenant_B/2026-02/settlement").path("paid").asInt() == 94);
		assertThat(get("/v1/invoices/tenant_B/2026-01/settlement").path("paid").asInt()).isEqualTo(64);
		assertThat(gateway.totalCharged()).isEqualByComparingTo("158");
		assertThat(jdbc.sql("SELECT count(*) FROM fake_gateway_ledger WHERE kind = 'CHARGE'").query(Long.class).single())
			.isEqualTo(1);
		assertThat(get("/v1/tenants/tenant_B/account").path("dueTotal").asInt()).isZero();

		// 6. 2월에 두 번 청구된 호출(8.1)을 번복한다. 94.2 - 8.1 = 86.1, 86원. 8원을 바로 돌려준다.
		JsonNode reversed = post("/v1/reversals", "{\"event_id\":\"evt_b_4_again\",\"reason\":\"같은 호출이 두 번 청구됨\"}", 200);
		assertThat(reversed.path("adjustedTotal").asInt()).isEqualTo(86);
		assertThat(reversed.path("refunded").asInt()).isEqualTo(8);
		assertThat(gateway.totalRefunded()).isEqualByComparingTo("8");
		// 1월 청구서 몫은 그대로다.
		assertThat(get("/v1/invoices/tenant_B/2026-01/settlement").path("refunded").asInt()).isZero();

		// 7. 고객 A는 두 달을 합쳐도 23원이라 계속 넘긴다. 청구서는 그대로 있다.
		JsonNode small = get("/v1/tenants/tenant_A/account");
		assertThat(small.path("dueTotal").asInt()).isEqualTo(23);
		assertThat(small.path("payable").asBoolean()).isFalse();
		assertThat(small.path("due")).hasSize(2);
		assertThat(get("/v1/invoices/tenant_A/2026-01").path("totalAmount").asInt()).isEqualTo(22);
	}

	private JsonNode confirm(JsonNode checkout, int amount, int expectedStatus) throws Exception {
		return post("/v1/payments/confirm", "{\"orderId\":\"" + checkout.path("orderId").asString()
				+ "\",\"paymentKey\":\"" + checkout.path("autoPaymentKey").asString() + "\",\"amount\":" + amount + "}",
				expectedStatus);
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

	private JsonNode get(String path) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
		return json.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
	}

	private JsonNode post(String path, String body, int expectedStatus) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
		HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(expectedStatus);
		return json.readTree(response.body());
	}
}
