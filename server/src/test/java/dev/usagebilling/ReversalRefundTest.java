package dev.usagebilling;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Predicate;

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
 * 번복과 즉시 환불 (V-09).
 * 청구서와 집계는 고치지 않고 차감 기록을 덧붙이며, 더 받은 돈은 곧바로 돌려준다.
 * 결제 회사가 실패하거나 응답을 잃어도 환불은 정확히 한 번만 일어난다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "app.demo.enabled=true", "spring.application.name=reversal-test", "app.refund.retry-ms=300",
				"app.refund.max-attempts=3",
				// 정답표의 22원으로 반올림과 환불을 끝까지 보려고 최소 결제 금액을 끈다. 최소 금액은 다른 시험에서 본다.
				"app.payment.minimum-amount=1" })
class ReversalRefundTest {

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
	void overchargeIsRefundedExactlyOnce() throws Exception {
		post("/v1/demo/answer-table", "", 200);
		waitForOverview(o -> o.path("queue").path("waiting").asLong() == 0
				&& o.path("archive").path("behind").asLong() == 0 && o.path("queue").path("accepted").asLong() == 7);

		// 마감 전에는 고칠 청구서가 없다.
		assertThat(reverse("evt_answer_6", 409).path("error").asString()).contains("마감 뒤에");

		post("/v1/periods/2026-01/close", "", 200);
		long usageBefore = jdbc.sql("SELECT sum(amount) FROM usage_sharded").query(Long.class).single();

		// 1. 결제. 22.087을 한 번 반올림한 22원을 받는다. 확정 요청이 두 번 와도 한 번만 받는다.
		JsonNode checkout = post("/v1/tenants/tenant_A/checkout", "", 200);
		assertThat(checkout.path("amount").asInt()).isEqualTo(22);
		String confirm = "{\"orderId\":\"" + checkout.path("orderId").asString() + "\",\"paymentKey\":\""
				+ checkout.path("autoPaymentKey").asString() + "\",\"amount\":22}";
		post("/v1/payments/confirm", confirm, 200);
		post("/v1/payments/confirm", confirm, 200);
		assertThat(get("/v1/invoices/tenant_A/2026-01/settlement").path("paid").asInt()).isEqualTo(22);
		assertThat(post("/v1/tenants/tenant_A/checkout", "", 409).path("error").asString()).contains("받을 금액이 없습니다");
		assertThat(gateway.totalCharged()).isEqualByComparingTo("22");

		// 2. 6번 호출(0.652)을 번복한다. 22.087 - 0.652 = 21.435, 다시 반올림하면 21원. 1원을 바로 돌려준다.
		JsonNode afterFirst = reverse("evt_answer_6", 200);
		assertThat(afterFirst.path("adjustedExact").decimalValue()).isEqualByComparingTo("21.435");
		assertThat(afterFirst.path("adjustedTotal").asInt()).isEqualTo(21);
		assertThat(afterFirst.path("refunded").asInt()).isEqualTo(1);
		assertThat(afterFirst.path("refunds").get(0).path("status").asString()).isEqualTo("SUCCEEDED");

		// 같은 이벤트는 두 번 번복할 수 없다.
		reverse("evt_answer_6", 409);

		// 3. 1번 호출(0.508)을 번복한다. 20.927은 반올림하면 여전히 21원이라 돌려줄 돈이 없다.
		JsonNode afterSecond = reverse("evt_answer_1", 200);
		assertThat(afterSecond.path("adjustedTotal").asInt()).isEqualTo(21);
		assertThat(afterSecond.path("refunds")).hasSize(1);

		// 4. 결제 회사가 환불을 받지 않는다. 정해 둔 횟수만큼 다시 시도한 뒤 사람이 보도록 남는다.
		gateway.setFailRefunds(true);
		JsonNode failing = reverse("evt_answer_4", 200); // 19.38을 덜어 1.547, 2원. 19원을 돌려줘야 한다
		assertThat(failing.path("adjustedTotal").asInt()).isEqualTo(2);
		assertThat(failing.path("refundPending").asInt()).isEqualTo(19);
		long stuck = failing.path("refunds").get(1).path("refundId").asLong();
		waitFor("needs attention", () -> get("/v1/refunds/attention").size() == 1);
		assertThat(get("/v1/refunds/attention").get(0).path("refundId").asLong()).isEqualTo(stuck);
		assertThat(get("/v1/refunds/attention").get(0).path("attempts").asInt()).isEqualTo(3);
		assertThat(gateway.totalRefunded()).isEqualByComparingTo("1");

		// 사람이 원인을 없앤 뒤 한참 지나 다시 시도시키면 끝난다. 결제 회사 쪽 기록에 이 환불이 없으므로
		// 새 멱등키로 보낸다. 같은 키에는 처음의 실패 응답이 되풀이될 수 있어서다. 환불은 한 번만 된다.
		String stuckKey = refundColumn(stuck, "idempotency_key");
		jdbc.sql("UPDATE refunds SET last_attempt_at = now() - interval '1 hour' WHERE refund_id = :id")
			.param("id", stuck)
			.update();
		gateway.setFailRefunds(false);
		post("/v1/refunds/" + stuck + "/retry", "", 200);
		assertThat(get("/v1/refunds/attention")).isEmpty();
		assertThat(gateway.totalRefunded()).isEqualByComparingTo("20");
		String newKey = refundColumn(stuck, "idempotency_key");
		assertThat(newKey).isNotEqualTo(stuckKey);

		// 4-1. 환불은 됐는데 우리 기록에는 "사람 확인 필요"로 남은 경우(응답을 끝내 받지 못함).
		//      다시 시도시키면 먼저 결제 회사 쪽 기록을 확인해, 다시 보내지 않고 끝난 것으로 적는다.
		//      마지막 시도가 오래전이어도 새 멱등키로 한 번 더 환불하지 않는다.
		String providerKey = refundColumn(stuck, "provider_refund_key");
		jdbc.sql("""
				UPDATE refunds SET status = 'NEEDS_ATTENTION', provider_refund_key = NULL, completed_at = NULL,
				       last_attempt_at = now() - interval '1 hour'
				 WHERE refund_id = :id
				""").param("id", stuck).update();
		post("/v1/refunds/" + stuck + "/retry", "", 200);
		assertThat(refundColumn(stuck, "status")).isEqualTo("SUCCEEDED");
		assertThat(refundColumn(stuck, "provider_refund_key")).isEqualTo(providerKey);
		assertThat(refundColumn(stuck, "idempotency_key")).isEqualTo(newKey);
		assertThat(gateway.totalRefunded()).isEqualByComparingTo("20");
		assertThat(jdbc.sql("SELECT count(*) FROM fake_gateway_ledger WHERE kind = 'REFUND'").query(Long.class).single())
			.isEqualTo(2);

		// 5. 결제 회사가 환불은 했는데 응답을 잃어버린다. 같은 키로 다시 물어 한 번만 환불된 것을 확인한다.
		gateway.loseNextRefundResponse();
		JsonNode lost = reverse("evt_answer_2", 200); // 1.547을 덜어 0원. 남은 2원을 돌려준다
		assertThat(lost.path("adjustedTotal").asInt()).isZero();
		waitFor("lost response recovered", () -> get("/v1/invoices/tenant_A/2026-01/settlement").path("refunded")
			.asInt() == 22);
		assertThat(gateway.totalRefunded()).isEqualByComparingTo("22");
		assertThat(jdbc.sql("SELECT count(*) FROM fake_gateway_ledger WHERE kind = 'REFUND'").query(Long.class).single())
			.isEqualTo(3);

		// 6. 받은 22원을 모두 돌려줬다. 청구서와 집계는 한 글자도 바뀌지 않았다.
		JsonNode invoice = get("/v1/invoices/tenant_A/2026-01");
		assertThat(invoice.path("exactAmount").decimalValue()).isEqualByComparingTo("22.087");
		assertThat(invoice.path("totalAmount").asInt()).isEqualTo(22);
		assertThat(jdbc.sql("SELECT sum(amount) FROM usage_sharded").query(Long.class).single()).isEqualTo(usageBefore);
		assertThat(jdbc.sql("SELECT sum(exact_amount) FROM billing_adjustments").query(BigDecimal.class).single())
			.isEqualByComparingTo("22.087");

		// 7. 아직 결제하지 않은 2월 청구서(0.8, 1원). 번복하면 환불 없이 받을 금액만 0원으로 줄어든다.
		//    결제창을 열어 둔 채 번복하면 그 주문은 닫혀, 예전 금액으로는 확정되지 않는다.
		post("/v1/periods/2026-02/close", "", 200);
		JsonNode stale = post("/v1/tenants/tenant_A/checkout", "", 200);
		assertThat(stale.path("amount").asInt()).isEqualTo(1);
		JsonNode unpaid = reverse("evt_answer_7", 200);
		assertThat(unpaid.path("adjustedTotal").asInt()).isZero();
		assertThat(unpaid.path("refunds")).isEmpty();
		assertThat(post("/v1/payments/confirm", "{\"orderId\":\"" + stale.path("orderId").asString()
				+ "\",\"paymentKey\":\"" + stale.path("autoPaymentKey").asString() + "\",\"amount\":1}", 409)
			.path("error")
			.asString()).contains("닫힌 결제");
		assertThat(post("/v1/tenants/tenant_A/checkout", "", 409).path("error").asString()).contains("받을 금액이 없습니다");
		assertThat(gateway.totalCharged()).isEqualByComparingTo("22");
	}

	private String refundColumn(long refundId, String column) {
		return jdbc.sql("SELECT " + column + " FROM refunds WHERE refund_id = :id")
			.param("id", refundId)
			.query(String.class)
			.single();
	}

	private JsonNode reverse(String eventId, int expectedStatus) throws Exception {
		return post("/v1/reversals", "{\"event_id\":\"" + eventId + "\",\"reason\":\"같은 호출이 두 번 청구됨\"}",
				expectedStatus);
	}

	private interface Check {

		boolean ok() throws Exception;
	}

	private void waitFor(String what, Check check) throws Exception {
		long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
		while (!check.ok()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("not reached: " + what);
			}
			Thread.sleep(100);
		}
	}

	private void waitForOverview(Predicate<JsonNode> condition) throws Exception {
		waitFor("overview", () -> condition.test(get("/v1/overview")));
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
