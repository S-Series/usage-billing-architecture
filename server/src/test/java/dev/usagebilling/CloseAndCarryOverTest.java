package dev.usagebilling;

import static org.assertj.core.api.Assertions.assertThat;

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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 월 마감과 이월 (V-07, V-08).
 * 대사가 어긋나거나 큐에 기다리는 건이 있으면 마감되지 않고 청구서도 만들어지지 않는다.
 * 마감된 달에 쓴 사용량이 늦게 도착하면 그 달의 집계와 청구서는 그대로 두고 다음 달 청구서에 실린다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "app.demo.enabled=true", "spring.application.name=close-test" })
class CloseAndCarryOverTest {

	@Value("${local.server.port}")
	int port;

	@Autowired
	ObjectMapper json;

	@Autowired
	JdbcClient jdbc;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void closeIsBlockedUntilEverythingMatchesAndLateUsageIsCarriedOver() throws Exception {
		post("/v1/demo/answer-table", 200);
		waitFor("caught up", this::caughtUp);

		// 1. 집계가 원본과 토큰 1개 다르면 마감되지 않는다.
		post("/v1/demo/drift", 200);
		JsonNode blockedByDrift = post("/v1/periods/2026-01/close", 409);
		assertThat(blockedByDrift.path("reasons").toString()).contains("다릅니다");
		assertThat(invoiceCount()).isZero();
		assertThat(periodStatus("2026-01")).isEqualTo("OPEN");
		post("/v1/demo/drift/undo", 200);

		// 2. 큐에 기다리는 건이 있으면 마감되지 않는다.
		post("/v1/demo/worker/stop", 200);
		post("/v1/demo/answer-table", 200);
		JsonNode blockedByQueue = post("/v1/periods/2026-01/close", 409);
		assertThat(blockedByQueue.path("reasons").toString()).contains("큐에서 기다리는");
		assertThat(invoiceCount()).isZero();
		post("/v1/demo/worker/start", 200);
		waitFor("caught up again", this::caughtUp);

		// 3. 모두 맞으면 마감되고, 대사를 통과했다는 표시가 붙은 청구서가 나온다.
		JsonNode closed = post("/v1/periods/2026-01/close", 200);
		assertThat(closed.path("invoices").asInt()).isEqualTo(1);
		assertThat(closed.path("invoicedTotal").asInt()).isEqualTo(22);
		JsonNode january = get("/v1/invoices/tenant_A/2026-01");
		assertThat(january.path("exactAmount").decimalValue()).isEqualByComparingTo("22.087");
		assertThat(january.path("reconciliationStatus").asString()).isEqualTo("MATCHED");

		// 4. 1월에 끝난 호출이 마감 뒤에 도착한다. 1월의 집계와 청구서는 그대로다.
		long januaryTokens = tokensBilledIn("2026-01");
		post("/v1/demo/late-event", 200);
		waitFor("late event applied", o -> caughtUp(o) && o.path("queue").path("accepted").asLong() == 15);
		assertThat(tokensBilledIn("2026-01")).isEqualTo(januaryTokens);
		assertThat(get("/v1/invoices/tenant_A/2026-01").path("exactAmount").decimalValue())
			.isEqualByComparingTo("22.087");
		assertThat(jdbc.sql("""
				SELECT sum(amount) FROM usage_sharded WHERE period_id = '2026-01' AND billing_period_id = '2026-02'
				""").query(Long.class).single()).isEqualTo(1500);

		// 5. 2월을 마감하면 2월 사용분 0.8에 이월된 1월 사용분 2.2가 더해진다.
		//    이월분도 요청한 시각(1월 20일)의 단가로 계산된다: 1000 x 0.0012 + 500 x 0.002.
		post("/v1/periods/2026-02/close", 200);
		JsonNode february = get("/v1/invoices/tenant_A/2026-02");
		assertThat(february.path("exactAmount").decimalValue()).isEqualByComparingTo("3.0");
		assertThat(february.path("totalAmount").asInt()).isEqualTo(3);
		long carriedLines = 0;
		for (JsonNode line : february.path("lines")) {
			if (line.path("usagePeriodId").asString().equals("2026-01")) {
				carriedLines++;
			}
		}
		assertThat(carriedLines).isEqualTo(2);
	}

	private boolean caughtUp(JsonNode overview) {
		return overview.path("queue").path("waiting").asLong() == 0
				&& overview.path("archive").path("behind").asLong() == 0
				&& overview.path("queue").path("accepted").asLong() > 0;
	}

	private long invoiceCount() {
		return jdbc.sql("SELECT count(*) FROM invoices").query(Long.class).single();
	}

	private String periodStatus(String periodId) {
		return jdbc.sql("SELECT status FROM billing_periods WHERE period_id = :id")
			.param("id", periodId)
			.query(String.class)
			.single();
	}

	private long tokensBilledIn(String periodId) {
		return jdbc.sql("SELECT coalesce(sum(amount), 0) FROM usage_sharded WHERE billing_period_id = :id")
			.param("id", periodId)
			.query(Long.class)
			.single();
	}

	private JsonNode waitFor(String what, Predicate<JsonNode> condition) throws Exception {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (true) {
			JsonNode overview = get("/v1/overview");
			if (condition.test(overview)) {
				return overview;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("not reached: " + what + ", last overview: " + overview);
			}
			Thread.sleep(200);
		}
	}

	private JsonNode get(String path) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
		return json.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
	}

	private JsonNode post(String path, int expectedStatus) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.POST(HttpRequest.BodyPublishers.noBody())
			.build();
		HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(expectedStatus);
		return json.readTree(response.body());
	}
}
