package dev.usagebilling;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaAdmin;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 자동 초기화. 시연이 끝나고 정해 둔 시간이 지나면 한 번 초기화하고, 다음 시연이 있기 전까지는 다시 하지 않는다.
 * DB만이 아니라 원본 보관과 큐에 쌓인 것도 함께 비운다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "app.demo.enabled=true", "spring.application.name=auto-reset-test",
				"app.demo.auto-reset-minutes=0.1" })
class AutoResetTest {

	@Value("${local.server.port}")
	int port;

	@Value("${app.topic}")
	String topic;

	@Autowired
	ObjectMapper json;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	KafkaAdmin kafkaAdmin;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void resetsOnceAfterTheDemoEndsAndNotAgainUntilTheNextOne() throws Exception {
		// 처음에는 손댄 것이 없어 초기화할 것도 없다.
		JsonNode idle = get("/v1/demo/auto-reset");
		assertThat(idle.path("enabled").asBoolean()).isTrue();
		assertThat(idle.path("pending").asBoolean()).isFalse();

		// 1. 시연: 정답표를 넣는다. "손댐" 표시가 DB에 남는다.
		post("/v1/demo/answer-table");
		assertThat(get("/v1/demo/auto-reset").path("pending").asBoolean()).isTrue();
		assertThat(dirtyInDb()).isTrue();
		waitFor("applied", () -> get("/v1/overview").path("queue").path("applied").asLong() == 6);
		assertThat(queuedInKafka()).isEqualTo(7);

		// 2. 6초(0.1분)가 지나면 스스로 초기화한다. 집계, 원본 보관, 큐가 함께 빈다.
		waitFor("auto reset", () -> get("/v1/demo/auto-reset").path("resets").asLong() == 1);
		JsonNode after = get("/v1/overview");
		assertThat(after.path("queue").path("accepted").asLong()).isZero();
		assertThat(after.path("usage").path("billableTokens").asLong()).isZero();
		assertThat(after.path("archive").path("archived").asLong()).isZero();
		assertThat(count("processed_events")).isZero();
		assertThat(count("usage_sharded")).isZero();
		assertThat(queuedInKafka()).isZero();
		assertThat(dirtyInDb()).isFalse();
		assertThat(get("/v1/demo/auto-reset").path("pending").asBoolean()).isFalse();

		// 3. 다음 시연이 있기 전까지는 다시 하지 않는다. 보기만 하는 요청은 시연이 아니다.
		Thread.sleep(9_000);
		assertThat(get("/v1/demo/auto-reset").path("resets").asLong()).isEqualTo(1);

		// 4. 다시 시연하면 다시 센다. 초기화한 뒤에도 같은 정답표가 처음처럼 들어간다.
		post("/v1/demo/answer-table");
		waitFor("applied again", () -> get("/v1/overview").path("queue").path("applied").asLong() == 6);
		waitFor("second auto reset", () -> get("/v1/demo/auto-reset").path("resets").asLong() == 2);
		assertThat(count("processed_events")).isZero();
	}

	private boolean dirtyInDb() {
		return jdbc.sql("SELECT dirty FROM demo_state WHERE id = 1").query(Boolean.class).single();
	}

	private long count(String table) {
		return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
	}

	/** 큐에 실제로 남아 있는 건수: 구역마다 끝 위치에서 시작 위치를 뺀 값의 합. */
	private long queuedInKafka() throws Exception {
		try (Admin admin = Admin.create(kafkaAdmin.getConfigurationProperties())) {
			int partitions = admin.describeTopics(java.util.List.of(topic))
				.allTopicNames()
				.get(10, TimeUnit.SECONDS)
				.get(topic)
				.partitions()
				.size();
			Map<TopicPartition, OffsetSpec> first = new HashMap<>();
			Map<TopicPartition, OffsetSpec> last = new HashMap<>();
			for (int p = 0; p < partitions; p++) {
				first.put(new TopicPartition(topic, p), OffsetSpec.earliest());
				last.put(new TopicPartition(topic, p), OffsetSpec.latest());
			}
			var starts = admin.listOffsets(first).all().get(10, TimeUnit.SECONDS);
			var ends = admin.listOffsets(last).all().get(10, TimeUnit.SECONDS);
			long total = 0;
			for (TopicPartition tp : ends.keySet()) {
				total += ends.get(tp).offset() - starts.get(tp).offset();
			}
			return total;
		}
	}

	private interface Check {

		boolean ok() throws Exception;
	}

	private void waitFor(String what, Check check) throws Exception {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (!check.ok()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("not reached: " + what + " " + get("/v1/demo/auto-reset"));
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
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(""))
			.build();
		HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
	}
}
