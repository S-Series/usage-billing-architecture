package dev.usagebilling;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 워커 두 대 가운데 한 대가 갑자기 죽으면, 큐가 응답이 끊긴 것을 알아차린 뒤 남은 워커가 구역을 이어받는다.
 * 되살리면 다시 나눠 갖는다. 그 사이에 들어온 이벤트는 빠짐없이 한 번씩 반영된다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "app.demo.enabled=true", "app.worker.count=2",
				"spring.kafka.consumer.properties[session.timeout.ms]=6000",
				"spring.kafka.consumer.properties[heartbeat.interval.ms]=2000" })
class WorkerTakeoverTest {

	@Value("${local.server.port}")
	int port;

	@Autowired
	ObjectMapper json;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void survivingWorkerTakesOverAndNothingIsLostOrCountedTwice() throws Exception {
		waitFor("both workers share the partitions",
				o -> partitionsOf(o, 0).size() + partitionsOf(o, 1).size() == 10 && !partitionsOf(o, 0).isEmpty()
						&& !partitionsOf(o, 1).isEmpty());

		post("/v1/demo/worker/1/kill");
		JsonNode killed = get("/v1/overview");
		assertThat(killed.path("worker").path("workers").get(0).path("killed").asBoolean()).isTrue();

		// 죽은 워커의 구역에 들어온 이벤트는 큐에서 기다린다.
		post("/v1/demo/answer-table");

		JsonNode takenOver = waitFor("the surviving worker holds all partitions and the queue is drained",
				o -> partitionsOf(o, 1).size() == 10 && o.path("queue").path("waiting").asLong() == 0);
		assertThat(takenOver.path("queue").path("accepted").asLong()).isEqualTo(7);
		assertThat(takenOver.path("worker").path("distinctEvents").asLong()).isEqualTo(6);
		assertThat(takenOver.path("worker").path("duplicatesDropped").asLong()).isEqualTo(1);

		post("/v1/demo/worker/1/start");
		waitFor("the revived worker gets partitions back",
				o -> !partitionsOf(o, 0).isEmpty() && partitionsOf(o, 0).size() + partitionsOf(o, 1).size() == 10);

		// 같은 일곱 줄을 다시 보내면 전부 중복으로 걸러진다.
		post("/v1/demo/answer-table");
		JsonNode again = waitFor("the retransmission is consumed", o -> o.path("queue").path("consumed").asLong() == 14);
		assertThat(again.path("worker").path("distinctEvents").asLong()).isEqualTo(6);
		assertThat(again.path("worker").path("duplicatesDropped").asLong()).isEqualTo(8);
	}

	private static List<Integer> partitionsOf(JsonNode overview, int worker) {
		List<Integer> result = new ArrayList<>();
		overview.path("worker").path("workers").get(worker).path("partitions").forEach(p -> result.add(p.asInt()));
		return result;
	}

	private JsonNode waitFor(String what, Predicate<JsonNode> condition) throws Exception {
		long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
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

	private void post(String path) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.POST(HttpRequest.BodyPublishers.noBody())
			.build();
		HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
	}
}
