package dev.usagebilling;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.usagebilling.event.UsageEvent;
import dev.usagebilling.idle.IdleRest;
import dev.usagebilling.ingest.IngestService;
import dev.usagebilling.worker.WorkerGroup;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 쉬기와 깨어나기. 하던 일이 있으면 쉬지 않고, 쉬는 동안 큐에 들어온 것은 깨어난 뒤 책갈피부터 이어 읽어
 * 빠지지도 두 번 세지도 않아야 한다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "app.demo.enabled=true", "spring.application.name=idle-rest-test", "app.worker.count=2",
				"app.idle-rest-minutes=600", "spring.datasource.hikari.minimum-idle=0" })
class IdleRestTest {

	@Value("${local.server.port}")
	int port;

	@Autowired
	ObjectMapper json;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	IdleRest rest;

	@Autowired
	WorkerGroup workers;

	@Autowired
	IngestService ingest;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void restsOnlyWhenNothingIsLeftAndResumesFromTheBookmark() throws Exception {
		// 1. 워커를 모두 멈춘 채 이벤트를 넣으면 반영하지 않은 것이 남아 있어 쉬지 않는다.
		workers.stop();
		post("/v1/demo/answer-table");
		assertThat(rest.tryRest()).contains("반영하지 않은 이벤트");
		assertThat(rest.resting()).isFalse();

		// 2. 워커를 살려 모두 반영하고 보관까지 끝나면 쉰다.
		workers.start();
		waitFor("caught up", () -> caughtUp(7));
		long tokensBefore = billableTokens();
		assertThat(rest.tryRest()).isNull();
		assertThat(rest.resting()).isTrue();
		assertThat(workers.isRunning()).isFalse();

		// 3. 쉬는 동안 큐에 들어온 이벤트. 같은 것을 두 번 넣는다(재전송). 워커가 멈춰 있어 반영되지 않는다.
		String id = UUID.randomUUID().toString();
		UsageEvent late = new UsageEvent("v1", id, "tenant_A", "neon", new UsageEvent.Usage(700, 300),
				Instant.parse("2026-01-15T10:00:00Z"), Instant.parse("2026-01-15T10:00:05Z"),
				UsageEvent.Status.SUCCEEDED, null, null);
		assertThat(ingest.acceptAsync(late).get(10, TimeUnit.SECONDS)).isTrue();
		assertThat(ingest.acceptAsync(late).get(10, TimeUnit.SECONDS)).isTrue();
		Thread.sleep(1500);
		assertThat(rest.resting()).isTrue();
		assertThat(appliedCount()).isEqualTo(6);

		// 4. 요청이 오면 깨어난다. 책갈피부터 이어 읽어 한 번만 반영하고, 재전송은 중복으로 센다.
		get("/v1/overview");
		assertThat(rest.resting()).isFalse();
		waitFor("resumed", () -> caughtUp(9));
		JsonNode queue = get("/v1/overview").path("queue");
		assertThat(queue.path("applied").asLong()).isEqualTo(7);
		assertThat(queue.path("duplicates").asLong()).isEqualTo(2);
		assertThat(billableTokens()).isEqualTo(tokensBefore + 1000);
		assertThat(jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id = :id")
			.param("id", id)
			.query(Long.class)
			.single()).isEqualTo(1);

		// 5. 다시 쉬었다 깨어나도 같은 것을 다시 읽지 않는다.
		assertThat(rest.tryRest()).isNull();
		get("/v1/overview");
		Thread.sleep(2000);
		queue = get("/v1/overview").path("queue");
		assertThat(queue.path("applied").asLong()).isEqualTo(7);
		assertThat(queue.path("duplicates").asLong()).isEqualTo(2);
		assertThat(queue.path("waiting").asLong()).isZero();
	}

	private long appliedCount() {
		return jdbc.sql("SELECT coalesce(sum(applied_count), 0) FROM queue_offsets").query(Long.class).single();
	}

	private long billableTokens() throws Exception {
		return get("/v1/overview").path("usage").path("billableTokens").asLong();
	}

	private boolean caughtUp(long accepted) throws Exception {
		JsonNode o = get("/v1/overview");
		return o.path("queue").path("waiting").asLong() == 0 && o.path("archive").path("behind").asLong() == 0
				&& o.path("queue").path("accepted").asLong() == accepted;
	}

	private interface Check {

		boolean ok() throws Exception;
	}

	private void waitFor(String what, Check check) throws Exception {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (!check.ok()) {
			if (System.nanoTime() > deadline) {
				JsonNode o = get("/v1/overview");
				throw new AssertionError("not reached: " + what + " queue=" + o.path("queue").toString().substring(0, 90)
						+ " archive=" + o.path("archive") + " worker=" + o.path("worker").path("workers"));
			}
			Thread.sleep(100);
		}
	}

	private JsonNode get(String path) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
		return json.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
	}

	private void post(String path) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(""))
			.build();
		HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
	}
}
