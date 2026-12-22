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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * V-08. 원본 보관소에서 따로 더한 값과 집계가 같으면 일치로, 집계에 토큰 1개만 어긋나도 불일치로 나온다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = { "app.demo.enabled=true",
		// 다른 시험과 큐, DB, 보관소를 나눠 쓰지 않도록 따로 띄운다.
		"spring.application.name=reconciliation-test" })
class ReconciliationTest {

	@Value("${local.server.port}")
	int port;

	@Autowired
	ObjectMapper json;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void matchesWhenEqualAndCatchesASingleTokenOfDrift() throws Exception {
		post("/v1/demo/answer-table");
		// 같은 일곱 줄을 한 번 더 보낸다. 원본에는 같은 줄이 여러 번 쌓이지만 event_id로 한 번씩만 센다.
		post("/v1/demo/answer-table");
		waitFor("worker and archive caught up", o -> o.path("queue").path("accepted").asLong() >= 14
				&& o.path("queue").path("waiting").asLong() == 0 && o.path("archive").path("behind").asLong() == 0);

		JsonNode first = reconcileToday();
		assertThat(first).hasSize(1);
		assertThat(first.get(0).path("status").asString()).isEqualTo("MATCHED");
		assertThat(first.get(0).path("archiveEvents").asLong()).isEqualTo(6);
		assertThat(first.get(0).path("dbEvents").asLong()).isEqualTo(6);
		assertThat(first.get(0).path("archiveTokens").asLong()).isEqualTo(first.get(0).path("dbTokens").asLong());

		post("/v1/demo/drift");
		JsonNode drifted = reconcileToday();
		assertThat(drifted.get(0).path("status").asString()).isEqualTo("MISMATCHED");
		assertThat(drifted.get(0).path("diffCount").asInt()).isEqualTo(1);
		JsonNode diff = drifted.get(0).path("diffs").get(0);
		assertThat(diff.path("tenantId").asString()).isEqualTo("tenant_A");
		assertThat(diff.path("dbAmount").asLong() - diff.path("archiveAmount").asLong()).isEqualTo(1);

		post("/v1/demo/drift/undo");
		assertThat(reconcileToday().get(0).path("status").asString()).isEqualTo("MATCHED");
		assertThat(get("/v1/overview").path("reconciliations").get(0).path("status").asString()).isEqualTo("MATCHED");
	}

	/** 오늘 도착한 것만 대사한다. 다른 시험이 DB에 직접 넣은 날짜는 보지 않는다. */
	private JsonNode reconcileToday() throws Exception {
		String body = "{\"ingested_date\":\"" + java.time.LocalDate.now(java.time.ZoneOffset.UTC) + "\"}";
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/reconciliations"))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
		HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		return json.readTree(response.body());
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

	private JsonNode post(String path) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.POST(HttpRequest.BodyPublishers.noBody())
			.build();
		HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		return json.readTree(response.body());
	}
}
