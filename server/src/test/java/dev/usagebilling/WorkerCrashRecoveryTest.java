package dev.usagebilling;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 워커를 별도 프로세스로 띄우고 강제 종료한 뒤 되살린다 (docs/01-ingestion.md V-03, V-04).
 * 종료 시점은 DB 잠금으로 정한다. 시험이 잠금을 쥐고 있으면 워커의 저장이 그 문장에서 멈춘다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "app.role.worker=false")
class WorkerCrashRecoveryTest {

	static final int EVENTS = 30;
	static final int PARTITIONS = 10;
	static final String WORKER_APP_NAME = "worker-under-test";

	@Value("${local.server.port}")
	int port;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	DataSource dataSource;

	@Autowired
	PostgreSQLContainer postgres;

	@Autowired
	KafkaContainer kafka;

	final HttpClient http = HttpClient.newHttpClient();
	final List<Process> workers = new ArrayList<>();
	final String tenant = "tenant-" + UUID.randomUUID().toString().substring(0, 8);

	@AfterEach
	void killWorkers() {
		workers.forEach(Process::destroyForcibly);
	}

	/** V-03: 묶음을 저장하기 직전에 죽는다. 책갈피 행을 잡아 두어 저장의 첫 문장에서 멈추게 한다. */
	@Test
	void killedJustBeforeSaving() throws Exception {
		killWhileBlockedThenRecover("SELECT * FROM queue_offsets FOR UPDATE", "UPDATE queue_offsets%");
	}

	/**
	 * V-04: 저장 트랜잭션 도중에 죽는다. 합계 테이블을 잡아 두면 워커는 책갈피를 옮기고 event_id를 기록한 뒤
	 * 합계를 더하는 문장에서 멈춘다.
	 */
	@Test
	void killedInTheMiddleOfTheTransaction() throws Exception {
		killWhileBlockedThenRecover("LOCK TABLE usage_sharded IN SHARE ROW EXCLUSIVE MODE", "INSERT INTO usage_sharded%");
	}

	private void killWhileBlockedThenRecover(String lockSql, String blockedQueryPattern) throws Exception {
		Process first = startWorker("first");
		Map<Integer, Long> bookmarksBefore = bookmarks();
		assertThat(bookmarksBefore).hasSize(PARTITIONS);

		try (Connection lock = dataSource.getConnection()) {
			lock.setAutoCommit(false);
			try (Statement s = lock.createStatement()) {
				s.execute(lockSql);
			}
			sendEvents();

			// 워커가 잠금에 걸려 그 문장에서 멈출 때까지 기다린 뒤 강제 종료한다.
			waitUntil("worker blocked on " + blockedQueryPattern, () -> jdbc.sql("""
					SELECT count(*) FROM pg_stat_activity
					 WHERE application_name = :app AND wait_event_type = 'Lock' AND query LIKE :pattern
					""")
				.param("app", WORKER_APP_NAME)
				.param("pattern", "%" + blockedQueryPattern)
				.query(Long.class)
				.single() > 0);
			first.destroyForcibly().waitFor();
			lock.rollback();
		}
		// 죽은 워커의 DB 연결이 모두 정리될 때까지 기다린다.
		waitUntil("dead worker's connections closed",
				() -> jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE application_name = :app")
					.param("app", WORKER_APP_NAME)
					.query(Long.class)
					.single() == 0);

		// 합계, event_id 기록, 책갈피 어느 것도 반영되지 않았다.
		assertThat(bookmarks()).isEqualTo(bookmarksBefore);
		assertThat(processedCount()).isZero();
		assertThat(sum("amount")).isZero();

		// 되살아난 워커는 DB의 책갈피 다음부터 다시 읽는다. 유실 0건, 중복 반영 0건.
		startWorker("second");
		waitUntil("all events processed after restart", () -> processedCount() == EVENTS);
		assertThat(sum("event_count")).isEqualTo(EVENTS);
		assertThat(sum("amount")).isEqualTo(expectedTokens());
		assertThat(totalBookmark()).isEqualTo(total(bookmarksBefore) + EVENTS);

		// 같은 이벤트를 전부 다시 보낸다. 새 프로세스라 1분 기억이 비어 있어도 DB의 최종 방어선이 막는다.
		killWorkers();
		Process third = startWorker("third");
		sendEvents();
		waitUntil("retransmitted events consumed", () -> totalBookmark() == total(bookmarksBefore) + 2L * EVENTS);
		assertThat(third.isAlive()).isTrue();
		assertThat(processedCount()).isEqualTo(EVENTS);
		assertThat(sum("event_count")).isEqualTo(EVENTS);
		assertThat(sum("amount")).isEqualTo(expectedTokens());
	}

	private void sendEvents() throws Exception {
		for (int i = 0; i < EVENTS; i++) {
			String body = """
					{"schema_version":"v1","event_id":"%s-%d","tenant_id":"%s","model":"neon",
					 "usage":{"input_tokens":%d,"output_tokens":0},
					 "started_at":"2026-03-10T09:00:00Z","completed_at":"2026-03-10T09:00:02Z","status":"succeeded"}
					""".formatted(tenant, i, tenant, 100 + i);
			HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/events"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build();
			HttpResponse<String> ack = http.send(request, HttpResponse.BodyHandlers.ofString());
			assertThat(ack.statusCode()).as(ack.body()).isEqualTo(202);
		}
	}

	private static long expectedTokens() {
		long sum = 0;
		for (int i = 0; i < EVENTS; i++) {
			sum += 100 + i;
		}
		return sum;
	}

	/** 워커 역할만 켠 서버를 별도 프로세스로 띄우고, 큐 구역을 모두 배정받을 때까지 기다린다. */
	private Process startWorker(String name) throws Exception {
		String java = ProcessHandle.current().info().command().orElseThrow();
		File log = new File("build/worker-" + tenant + "-" + name + ".log");
		ProcessBuilder pb = new ProcessBuilder(java, "-jar", System.getProperty("app.jar"),
				// 죽은 워커를 큐가 빨리 알아차리게 한다. 기본값(45초)이면 시험이 그만큼 기다린다.
				"--spring.kafka.consumer.properties[session.timeout.ms]=10000",
				"--spring.kafka.consumer.properties[heartbeat.interval.ms]=2000");
		String url = postgres.getJdbcUrl();
		Map<String, String> env = pb.environment();
		env.put("DB_URL", url + (url.contains("?") ? "&" : "?") + "ApplicationName=" + WORKER_APP_NAME);
		env.put("DB_USER", postgres.getUsername());
		env.put("DB_PASSWORD", postgres.getPassword());
		env.put("KAFKA_BOOTSTRAP_SERVERS", kafka.getBootstrapServers());
		env.put("APP_ROLE_INGEST", "false");
		env.put("APP_ROLE_BILLING", "false");
		env.put("PORT", "0");
		pb.redirectErrorStream(true).redirectOutput(log);
		Process p = pb.start();
		workers.add(p);
		waitUntil("worker '" + name + "' assigned all partitions (" + log + ")", () -> {
			assertThat(p.isAlive()).as("worker process is running, see " + log).isTrue();
			try {
				String out = Files.readString(log.toPath());
				return IntStream.range(0, PARTITIONS)
					.allMatch(i -> out.contains("assigned usage-events-" + i + " "));
			}
			catch (java.io.IOException e) {
				return false;
			}
		});
		return p;
	}

	private Map<Integer, Long> bookmarks() {
		Map<Integer, Long> result = new java.util.TreeMap<>();
		jdbc.sql("SELECT partition_no, next_offset FROM queue_offsets WHERE topic = 'usage-events'")
			.query((rs, n) -> result.put(rs.getInt(1), rs.getLong(2)))
			.list();
		return result;
	}

	private long totalBookmark() {
		return total(bookmarks());
	}

	private static long total(Map<Integer, Long> bookmarks) {
		return bookmarks.values().stream().mapToLong(Long::longValue).sum();
	}

	private long processedCount() {
		return jdbc.sql("SELECT count(*) FROM processed_events WHERE tenant_id = :tenant")
			.param("tenant", tenant)
			.query(Long.class)
			.single();
	}

	private long sum(String column) {
		return jdbc.sql("SELECT coalesce(sum(" + column + "), 0) FROM usage_sharded "
				+ "WHERE tenant_id = :tenant AND metric_type = 'input_tokens'")
			.param("tenant", tenant)
			.query(Long.class)
			.single();
	}

	private static void waitUntil(String what, BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("not reached within 120 seconds: " + what);
			}
			Thread.sleep(200);
		}
	}
}
