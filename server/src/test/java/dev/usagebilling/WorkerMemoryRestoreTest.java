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

import dev.usagebilling.worker.UsageWorker;
import dev.usagebilling.worker.WorkerGroup;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 재시작했거나 구역을 새로 맡은 워커는 큐에 남은 이벤트를 다시 읽어 최근 event_id의 기억을 되살린다 (C-08).
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "app.demo.enabled=true", "spring.application.name=memory-restore-test",
				"app.refund.retry-ms=300", "app.refund.max-attempts=3" })
class WorkerMemoryRestoreTest {

	@Value("${local.server.port}")
	int port;

	@Autowired
	ObjectMapper json;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	WorkerGroup workers;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void aWorkerThatTakesAPartitionRebuildsItsRecentMemoryFromTheQueue() throws Exception {
		// 1. 정답표 일곱 줄. 3번은 2번의 재전송이라 여섯 건이 반영되고 한 건이 중복이다.
		post("/v1/demo/answer-table", "", 200);
		waitFor("caught up", () -> caughtUp(7));
		assertThat(get("/v1/overview").path("queue").path("applied").asLong()).isEqualTo(6);
		assertThat(workers.workers().stream().mapToLong(UsageWorker::restoredEventIds).sum()).isZero();

		// 2. 워커를 멈췄다 다시 켠다. 구역을 다시 맡으면서 책갈피 앞의 최근 이벤트를 큐에서 다시 읽어 기억한다.
		post("/v1/demo/worker/stop", "", 200);
		post("/v1/demo/worker/start", "", 200);
		waitFor("memory restored",
				() -> workers.workers().stream().mapToLong(UsageWorker::restoredEventIds).sum() == 7);

		// 3. 같은 일곱 줄이 다시 온다. 집계는 그대로이고 일곱 건 모두 중복으로 걸러진다.
		long usageBefore = jdbc.sql("SELECT sum(amount) FROM usage_sharded").query(Long.class).single();
		post("/v1/demo/answer-table", "", 200);
		waitFor("caught up again", () -> caughtUp(14));
		JsonNode queue = get("/v1/overview").path("queue");
		assertThat(queue.path("applied").asLong()).isEqualTo(6);
		assertThat(queue.path("duplicates").asLong()).isEqualTo(8);
		assertThat(jdbc.sql("SELECT sum(amount) FROM usage_sharded").query(Long.class).single()).isEqualTo(usageBefore);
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
