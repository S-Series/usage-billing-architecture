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
 * 시연용 완전 초기화와 오류 청구 시연.
 * 초기화는 집계, 청구서, 결제와 환불, 대사, 원본 보관을 함께 비워야 하고, 그 뒤에 처음부터 다시 쓸 수 있어야 한다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "app.demo.enabled=true", "spring.application.name=demo-reset-test",
				"app.refund.retry-ms=300", "app.refund.max-attempts=3" })
class DemoResetTest {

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
	void resetClearsEverythingTogetherAndTheWrongChargeScenarioRuns() throws Exception {
		// 1. 데이터를 쌓는다: 정답표와 고객 B, 1월 마감.
		post("/v1/demo/answer-table", "", 200);
		post("/v1/demo/tenant-b", "", 200);
		waitFor("caught up", () -> caughtUp(12));
		post("/v1/periods/2026-01/close", "", 200);
		assertThat(get("/v1/overview").path("invoiceCount").asInt()).isEqualTo(2);

		// 2. 완전 초기화. 집계, 청구서, 마감, 원본 보관, 화면의 건수가 함께 비고 단가표와 고객은 남는다.
		JsonNode reset = post("/v1/demo/reset", "", 200);
		assertThat(reset.path("events").asInt()).isEqualTo(11);
		assertThat(reset.path("invoices").asInt()).isEqualTo(2);
		JsonNode empty = get("/v1/overview");
		assertThat(empty.path("queue").path("accepted").asLong()).isZero();
		assertThat(empty.path("queue").path("waiting").asLong()).isZero();
		assertThat(empty.path("queue").path("applied").asLong()).isZero();
		assertThat(empty.path("archive").path("archived").asLong()).isZero();
		assertThat(empty.path("archive").path("behind").asLong()).isZero();
		assertThat(empty.path("invoiceCount").asInt()).isZero();
		assertThat(empty.path("periods")).isEmpty();
		assertThat(empty.path("usage").path("succeededEvents").asLong()).isZero();
		for (String table : new String[] { "processed_events", "usage_sharded", "invoices", "invoice_lines", "payments",
				"refunds", "billing_adjustments", "reconciliation_runs", "billing_periods" }) {
			assertThat(jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single()).as(table).isZero();
		}
		assertThat(jdbc.sql("SELECT count(*) FROM price_versions").query(Long.class).single()).isEqualTo(6);
		assertThat(jdbc.sql("SELECT count(*) FROM tenants").query(Long.class).single()).isEqualTo(2);

		// 3. 초기화 바로 뒤에 같은 event_id의 정답표를 다시 보내도 중복으로 버려지지 않는다.
		//    큐에 남아 있는 예전 이벤트는 다시 읽히지 않는다.
		post("/v1/demo/answer-table", "", 200);
		// 4. 오류 청구 시연: 16,000원 청구에 1,000원이 두 번 청구된 몫이다.
		JsonNode sent = post("/v1/demo/wrong-charge", "", 200);
		assertThat(sent.path("duplicateEventId").asString()).isEqualTo("evt_c_16000_1000_3_again");
		waitFor("caught up again", () -> caughtUp(11));
		assertThat(get("/v1/overview").path("usage").path("succeededEvents").asLong()).isEqualTo(9);
		post("/v1/periods/2026-01/close", "", 200);
		assertThat(get("/v1/invoices/tenant_A/2026-01").path("totalAmount").asInt()).isEqualTo(22);
		assertThat(get("/v1/invoices/tenant_C/2026-01").path("totalAmount").asInt()).isEqualTo(16000);

		JsonNode checkout = post("/v1/tenants/tenant_C/checkout", "", 200);
		assertThat(checkout.path("amount").asInt()).isEqualTo(16000);
		confirm(checkout, 16000, 200);
		assertThat(gateway.totalCharged()).isEqualByComparingTo("16000");

		JsonNode reversed = post("/v1/reversals",
				"{\"event_id\":\"evt_c_16000_1000_3_again\",\"reason\":\"같은 호출이 두 번 청구됨\"}", 200);
		assertThat(reversed.path("adjustedTotal").asInt()).isEqualTo(15000);
		assertThat(reversed.path("refunded").asInt()).isEqualTo(1000);
		assertThat(gateway.totalRefunded()).isEqualByComparingTo("1000");

		// 5. 금액을 바꿔 보낼 수 있다. 말이 안 되는 금액은 받지 않는다.
		post("/v1/demo/wrong-charge?total=1500&wrong=1000", "", 400);
		assertThat(post("/v1/demo/wrong-charge?total=30000&wrong=2500", "", 200).path("accepted").asInt()).isEqualTo(4);
	}

	private boolean caughtUp(long accepted) throws Exception {
		JsonNode o = get("/v1/overview");
		return o.path("queue").path("waiting").asLong() == 0 && o.path("archive").path("behind").asLong() == 0
				&& o.path("queue").path("accepted").asLong() == accepted;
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
