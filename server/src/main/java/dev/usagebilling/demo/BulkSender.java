package dev.usagebilling.demo;

import java.time.Clock;
import java.time.Instant;
import java.util.Random;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import dev.usagebilling.event.UsageEvent;
import dev.usagebilling.ingest.IngestService;

/**
 * 시연용 대량 전송. 가상 고객 1,000곳의 이벤트를 만들어 수집 경로로 한꺼번에 보내고,
 * 보낸 건수와 반영된 건수가 맞을 때까지 지켜본다.
 * 값은 만들어 낸 것이다. 실제 호출 기록(BurstGPT)을 쓰는 생성기는 따로 만든다.
 */
@Component
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true")
public class BulkSender {

	public static final int MAX_COUNT = 200_000;

	private static final Logger log = LoggerFactory.getLogger(BulkSender.class);
	private static final int TENANTS = 1000;
	private static final long CATCH_UP_TIMEOUT_MS = 15 * 60 * 1000;

	/**
	 * @param state SENDING(보내는 중), CATCHING_UP(워커가 따라잡는 중), DONE(모두 반영), TIMED_OUT
	 * @param sendSeconds 모두 접수되기까지 걸린 시간
	 * @param totalSeconds 보내기 시작부터 모두 반영되기까지 걸린 시간
	 */
	public record Status(long runId, int requested, long accepted, long notAccepted, long applied, String state,
			Double sendSeconds, Double totalSeconds) {
	}

	private final IngestService ingest;
	private final JdbcClient jdbc;
	private final Clock clock;

	private long runId;
	private int requested;
	private final AtomicLong accepted = new AtomicLong();
	private final AtomicLong notAccepted = new AtomicLong();
	private volatile long applied;
	private volatile String state;
	private volatile Double sendSeconds;
	private volatile Double totalSeconds;

	public BulkSender(IngestService ingest, JdbcClient jdbc, Clock clock) {
		this.ingest = ingest;
		this.jdbc = jdbc;
		this.clock = clock;
	}

	/** @return 시작했으면 true. 앞선 묶음이 아직 끝나지 않았으면 false. */
	public synchronized boolean start(int count) {
		if ("SENDING".equals(state) || "CATCHING_UP".equals(state)) {
			return false;
		}
		runId = clock.millis();
		requested = count;
		accepted.set(0);
		notAccepted.set(0);
		applied = 0;
		sendSeconds = null;
		totalSeconds = null;
		state = "SENDING";
		long id = runId;
		Thread.ofPlatform().name("bulk-sender").daemon().start(() -> run(id, count));
		return true;
	}

	public synchronized Status status() {
		return state == null ? null
				: new Status(runId, requested, accepted.get(), notAccepted.get(), applied, state, sendSeconds,
						totalSeconds);
	}

	private void run(long id, int count) {
		long startedNanos = System.nanoTime();
		try {
			// 같은 시드면 같은 값이 나온다. event_id에는 실행 번호가 들어가 매번 새것이다.
			Random random = new Random(42);
			Semaphore inFlight = new Semaphore(5000);
			for (int i = 0; i < count; i++) {
				inFlight.acquire();
				ingest.acceptAsync(event(id, i, random)).whenComplete((ok, error) -> {
					(Boolean.TRUE.equals(ok) ? accepted : notAccepted).incrementAndGet();
					inFlight.release();
				});
			}
			inFlight.acquire(5000);
			sendSeconds = seconds(startedNanos);
			state = "CATCHING_UP";

			String prefix = "bulk-" + id + "-%";
			long deadline = System.currentTimeMillis() + CATCH_UP_TIMEOUT_MS;
			while (true) {
				applied = jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id LIKE :prefix")
					.param("prefix", prefix)
					.query(Long.class)
					.single();
				if (applied >= accepted.get()) {
					totalSeconds = seconds(startedNanos);
					state = "DONE";
					return;
				}
				if (System.currentTimeMillis() > deadline) {
					state = "TIMED_OUT";
					return;
				}
				Thread.sleep(200);
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			state = "TIMED_OUT";
		}
		catch (Exception e) {
			log.error("bulk run {} stopped by error", id, e);
			state = "TIMED_OUT";
		}
	}

	private UsageEvent event(long id, int i, Random random) {
		// 고객 두 곳이 전체의 절반쯤을 쓴다 (docs/05-scenario-data.md 3장).
		double pick = random.nextDouble();
		int tenant = pick < 0.30 ? 1 : pick < 0.50 ? 2 : 3 + random.nextInt(TENANTS - 2);
		boolean failed = random.nextDouble() < 0.03;
		boolean large = random.nextDouble() < 0.15;
		long input = 20 + (long) Math.min(8000, Math.exp(5.5 + random.nextGaussian()));
		long output = failed ? 0 : 1 + (long) Math.min(4000, Math.exp(4.5 + random.nextGaussian()));
		Instant completed = clock.instant();
		Instant started = completed.minusMillis(300 + random.nextInt(8000));
		return new UsageEvent("v1", "bulk-" + id + "-" + i, "vt_%04d".formatted(tenant), large ? "4-hydrogen" : "neon",
				new UsageEvent.Usage(input, output), started, completed,
				failed ? UsageEvent.Status.FAILED : UsageEvent.Status.SUCCEEDED, null, null);
	}

	private static double seconds(long startedNanos) {
		return Math.round((System.nanoTime() - startedNanos) / 1e7) / 100.0;
	}
}
