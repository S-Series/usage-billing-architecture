package dev.usagebilling.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import dev.usagebilling.TestcontainersConfiguration;
import dev.usagebilling.event.UsageEvent;

/**
 * 묶음 저장의 성질을 워커의 1분 기억 없이 DB만으로 확인한다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "app.role.worker=false")
class BatchWriterTest {

	@Autowired
	BatchWriter writer;

	@Autowired
	JdbcClient jdbc;

	String topic;
	String tenant;

	@BeforeEach
	void freshNames() {
		String suffix = UUID.randomUUID().toString().substring(0, 8);
		topic = "topic-" + suffix;
		tenant = "tenant-" + suffix;
		assertThat(writer.loadOrInitOffset(topic, 0)).isZero();
	}

	@Test
	void sameEventInTwoBatchesIsCountedOnce() {
		// 워커의 기억이 사라진 뒤에 온 재전송. 최종 방어선은 processed_events의 기본 키다.
		assertThat(writer.write(topic, 0, 0, 2, List.of(event("a", 100), event("b", 200)))).isTrue();
		assertThat(writer.write(topic, 0, 2, 4, List.of(event("b", 200), event("c", 300)))).isTrue();

		assertThat(inputTokens()).isEqualTo(600);
		assertThat(eventCount()).isEqualTo(3);
		assertThat(processedCount()).isEqualTo(3);
		assertThat(bookmark()).isEqualTo(4);
	}

	@Test
	void batchOfOnlyDuplicatesMovesBookmarkButAddsNothing() {
		assertThat(writer.write(topic, 0, 0, 2, List.of(event("a", 100), event("b", 200)))).isTrue();
		assertThat(writer.write(topic, 0, 2, 4, List.of(event("a", 100), event("b", 200)))).isTrue();

		assertThat(inputTokens()).isEqualTo(300);
		assertThat(bookmark()).isEqualTo(4);
	}

	@Test
	void lateWorkerIsRejectedAndChangesNothing() {
		// 다른 워커가 0 ~ 2번을 이미 저장했다.
		assertThat(writer.write(topic, 0, 0, 3, List.of(event("a", 100), event("b", 200), event("c", 300)))).isTrue();

		// 늦게 깨어난 워커는 여전히 0번부터라고 알고 있다. 새 이벤트가 섞여 있어도 묶음 전체가 거절된다.
		boolean saved = writer.write(topic, 0, 0, 4, List.of(event("a", 100), event("b", 200), event("z", 999)));

		assertThat(saved).isFalse();
		assertThat(inputTokens()).isEqualTo(600);
		assertThat(processedCount()).isEqualTo(3);
		assertThat(bookmark()).isEqualTo(3);
	}

	@Test
	void twoWorkersSavingTheSameRangeAtOnceOnlyOneWins() throws Exception {
		int rounds = 20;
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			for (int i = 0; i < rounds; i++) {
				long from = i;
				// 두 워커가 같은 위치의 같은 이벤트를 동시에 저장하려 한다.
				List<UsageEvent> batch = List.of(event("r" + i, 10));
				CyclicBarrier together = new CyclicBarrier(2);
				Callable<Boolean> save = () -> {
					together.await();
					return writer.write(topic, 0, from, from + 1, batch);
				};
				Future<Boolean> first = pool.submit(save);
				Future<Boolean> second = pool.submit(save);
				assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
			}
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(inputTokens()).isEqualTo(10L * rounds);
		assertThat(eventCount()).isEqualTo(rounds);
		assertThat(bookmark()).isEqualTo(rounds);
	}

	@Test
	void failureInsideTheTransactionLeavesNoTrace() {
		assertThat(writer.write(topic, 0, 0, 1, List.of(event("a", 100)))).isTrue();

		// 책갈피를 옮기고 event_id까지 기록한 뒤, 합계를 더하는 단계에서 실패한다 (음수 합계는 테이블이 거부).
		List<UsageEvent> batch = List.of(event("b", 200), event("broken", -500));
		assertThatThrownBy(() -> writer.write(topic, 0, 1, 3, batch)).isInstanceOf(RuntimeException.class);

		assertThat(bookmark()).isEqualTo(1);
		assertThat(processedCount()).isEqualTo(1);
		assertThat(inputTokens()).isEqualTo(100);

		// 같은 위치에서 다시 저장하면 빠짐없이 한 번만 반영된다.
		assertThat(writer.write(topic, 0, 1, 2, List.of(event("b", 200)))).isTrue();
		assertThat(inputTokens()).isEqualTo(300);
		assertThat(bookmark()).isEqualTo(2);
	}

	private UsageEvent event(String name, long inputTokens) {
		Instant started = Instant.parse("2026-03-10T09:00:00Z");
		return new UsageEvent("v1", tenant + "-" + name, tenant, "neon", new UsageEvent.Usage(inputTokens, 1), started,
				started.plusSeconds(2), UsageEvent.Status.SUCCEEDED, null, Instant.parse("2026-03-10T09:00:03Z"));
	}

	private long inputTokens() {
		return jdbc.sql("""
				SELECT coalesce(sum(amount), 0) FROM usage_sharded
				 WHERE tenant_id = :tenant AND metric_type = 'input_tokens'
				""").param("tenant", tenant).query(Long.class).single();
	}

	private long eventCount() {
		return jdbc.sql("""
				SELECT coalesce(sum(event_count), 0) FROM usage_sharded
				 WHERE tenant_id = :tenant AND metric_type = 'input_tokens'
				""").param("tenant", tenant).query(Long.class).single();
	}

	private long processedCount() {
		return jdbc.sql("SELECT count(*) FROM processed_events WHERE tenant_id = :tenant")
			.param("tenant", tenant)
			.query(Long.class)
			.single();
	}

	private long bookmark() {
		return jdbc.sql("SELECT next_offset FROM queue_offsets WHERE topic = :topic AND partition_no = 0")
			.param("topic", topic)
			.query(Long.class)
			.single();
	}
}
