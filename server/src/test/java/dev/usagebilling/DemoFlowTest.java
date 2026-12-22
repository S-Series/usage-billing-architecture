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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 화면이 쓰는 시연 기능: 정답표 넣기, 워커 멈춤과 재개, 단계별 숫자.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "app.demo.enabled=true")
class DemoFlowTest {

	@Value("${local.server.port}")
	int port;

	@Autowired
	ObjectMapper json;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void stoppedWorkerLetsEventsWaitAndResumesFromTheBookmark() throws Exception {
		// 워커를 멈추면 접수는 계속되고 큐에 쌓인다.
		assertThat(post("/v1/demo/worker/stop", "").path("running").asBoolean()).isFalse();
		assertThat(post("/v1/demo/answer-table", "").path("accepted").asInt()).isEqualTo(7);
		Thread.sleep(1500);
		JsonNode stopped = get("/v1/overview");
		assertThat(stopped.path("queue").path("accepted").asLong()).isEqualTo(7);
		assertThat(stopped.path("queue").path("waiting").asLong()).isEqualTo(7);
		assertThat(stopped.path("worker").path("running").asBoolean()).isFalse();

		// 재개하면 책갈피 다음부터 읽어 모두 처리한다.
		assertThat(post("/v1/demo/worker/start", "").path("running").asBoolean()).isTrue();
		JsonNode resumed = waitForOverview(o -> o.path("queue").path("waiting").asLong() == 0);
		assertThat(resumed.path("worker").path("distinctEvents").asLong()).isEqualTo(6);
		assertThat(resumed.path("worker").path("duplicatesDropped").asLong()).isEqualTo(1);
		assertThat(resumed.path("usage").path("succeededEvents").asLong()).isEqualTo(5);
		assertThat(resumed.path("usage").path("failedEvents").asLong()).isEqualTo(1);

		// 같은 일곱 줄을 다시 넣으면 전부 중복으로 걸러진다.
		post("/v1/demo/answer-table", "");
		JsonNode again = waitForOverview(o -> o.path("queue").path("consumed").asLong() == 14);
		assertThat(again.path("worker").path("distinctEvents").asLong()).isEqualTo(6);
		assertThat(again.path("worker").path("duplicatesDropped").asLong()).isEqualTo(8);

		waitForOverview(o -> o.path("archive").path("behind").asLong() == 0);
		JsonNode closed = post("/v1/periods/2026-01/close", "");
		assertThat(closed.path("closed").asBoolean()).as(closed.toString()).isTrue();
		assertThat(closed.path("invoicedTotal").asInt()).isEqualTo(22);
		JsonNode withInvoice = get("/v1/overview");
		assertThat(withInvoice.path("invoices").get(0).path("exactAmount").decimalValue()).isEqualByComparingTo("22.087");
		assertThat(withInvoice.path("invoices").get(0).path("lines")).hasSize(5);
	}

	private JsonNode waitForOverview(java.util.function.Predicate<JsonNode> condition) throws Exception {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (true) {
			JsonNode overview = get("/v1/overview");
			if (condition.test(overview)) {
				return overview;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("condition not met, last overview: " + overview);
			}
			Thread.sleep(200);
		}
	}

	private JsonNode get(String path) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
		return json.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
	}

	private JsonNode post(String path, String body) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
		HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		return json.readTree(response.body());
	}
}
