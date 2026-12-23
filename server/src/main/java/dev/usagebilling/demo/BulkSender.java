package dev.usagebilling.demo;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import dev.usagebilling.event.UsageEvent;
import dev.usagebilling.ingest.IngestService;
import dev.usagebilling.overview.QueueStats;

/**
 * 시연용 대량 전송. 이벤트를 수집 경로로 한꺼번에 보내고, 접수된 건수와 반영된 건수가 맞는지 확인한다.
 * 토큰 수와 모델은 실제 호출 기록(BurstGPT)에서 가져오고, 고객은 가상 고객 1,000곳에 배정한다
 * (docs/05-scenario-data.md). 기록을 여러 번 돌려 쓸 때는 매번 새 event_id를 붙인다.
 */
@Component
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true")
public class BulkSender {

	public static final int MAX_COUNT = 1_000_000;

	private static final Logger log = LoggerFactory.getLogger(BulkSender.class);
	private static final int TENANTS = 1000;
	private static final int IN_FLIGHT = 5000;
	private static final long CATCH_UP_TIMEOUT_MS = 60 * 60 * 1000;

	/**
	 * @param state SENDING(보내는 중), CATCHING_UP(워커가 따라잡는 중), DONE(모두 반영), TIMED_OUT
	 * @param sent 지금까지 보낸 건수
	 * @param applied 반영된 건수. 따라잡는 동안에는 큐에 남은 건수로 어림한 값이고, 끝나면 DB에서 센 값이다.
	 * @param sendSeconds 모두 접수되기까지 걸린 시간
	 * @param totalSeconds 보내기 시작부터 모두 반영되기까지 걸린 시간
	 * @param source 값의 출처
	 */
	public record Status(long runId, int requested, long sent, long accepted, long notAccepted, long applied,
			String state, boolean stoppedEarly, Double sendSeconds, Double totalSeconds, String source) {
	}

	/** 실제 호출 기록에서 읽은 값. 한 줄이 호출 한 번이다. */
	private record Recorded(int[] requestTokens, int[] responseTokens, boolean[] largeModel) {
	}

	private final IngestService ingest;
	private final JdbcClient jdbc;
	private final QueueStats queueStats;
	private final Clock clock;
	private final Path dataFile;
	private final dev.usagebilling.archive.LocalFolderArchive archive;
	private Recorded recorded;
	private boolean recordedLoaded;

	private long runId;
	private int requested;
	private final AtomicLong sent = new AtomicLong();
	private final AtomicLong accepted = new AtomicLong();
	private final AtomicLong notAccepted = new AtomicLong();
	private volatile long applied;
	private volatile String state;
	private volatile boolean cancelled;
	private volatile Double sendSeconds;
	private volatile Double totalSeconds;
	private volatile String source;

	public BulkSender(IngestService ingest, JdbcClient jdbc, QueueStats queueStats, Clock clock,
			dev.usagebilling.archive.LocalFolderArchive archive, @Value("${app.demo.data-file:}") String dataFile) {
		this.archive = archive;
		this.ingest = ingest;
		this.jdbc = jdbc;
		this.queueStats = queueStats;
		this.clock = clock;
		this.dataFile = DemoData.resolve(dataFile);
	}

	public boolean isActive() {
		return "SENDING".equals(state) || "CATCHING_UP".equals(state);
	}

	/** @return 시작했으면 true. 앞선 묶음이 아직 끝나지 않았으면 false. */
	public synchronized boolean start(int count) {
		if (isActive()) {
			return false;
		}
		runId = clock.millis();
		requested = count;
		sent.set(0);
		accepted.set(0);
		notAccepted.set(0);
		applied = 0;
		cancelled = false;
		sendSeconds = null;
		totalSeconds = null;
		state = "SENDING";
		long id = runId;
		Thread.ofPlatform().name("bulk-sender").daemon().start(() -> run(id, count));
		return true;
	}

	/** 보내는 중이면 멈춘다. 이미 접수된 것은 그대로 처리된다. */
	public boolean cancel() {
		boolean sending = "SENDING".equals(state);
		cancelled = true;
		return sending;
	}

	/** @param waiting 지금 큐에서 기다리는 건수. 진행 중일 때 반영 건수를 어림하는 데 쓴다. */
	public synchronized Status status(long waiting) {
		long appliedNow = isActive() ? Math.max(0, accepted.get() - waiting) : applied;
		return state == null ? null
				: new Status(runId, requested, sent.get(), accepted.get(), notAccepted.get(), appliedNow, state,
						cancelled && sent.get() < requested, sendSeconds, totalSeconds, source);
	}

	/** 지난 대량 전송의 진행 표시를 지운다. */
	public synchronized void forget() {
		if (!isActive()) {
			state = null;
		}
	}

	/** 대량 전송으로 생긴 가상 고객의 기록만 지운다. */
	public synchronized Map<String, Object> clear() {
		int events = jdbc.sql("DELETE FROM processed_events WHERE event_id LIKE 'bulk-%'").update();
		int usage = jdbc.sql("DELETE FROM usage_sharded WHERE tenant_id LIKE 'vt\\_%'").update();
		// 원본에서도 함께 뺀다. 한쪽에만 남으면 대사가 어긋난 것으로 본다.
		long archived = archive.removeLines(line -> line.contains("\"event_id\":\"bulk-"));
		state = null;
		return Map.of("deletedEventIds", events, "deletedUsageRows", usage, "deletedArchiveLines", archived);
	}

	private void run(long id, int count) {
		long startedNanos = System.nanoTime();
		try {
			Recorded data = recorded();
			source = data != null ? "BurstGPT 실제 호출 기록(CC BY 4.0)" + (DemoData.isSample(dataFile) ? " 표본 " : " ") + data.requestTokens().length + "줄 (고객은 가상 배정)"
					: "만들어 낸 값 (BurstGPT 파일 없음)";
			// 같은 시드면 같은 값이 나온다. event_id에는 실행 번호가 들어가 매번 새것이다.
			Random random = new Random(42);
			Semaphore inFlight = new Semaphore(IN_FLIGHT);
			// 한 건씩 만들어 바로 보낸다. 전체를 메모리에 올리지 않는다.
			for (int i = 0; i < count && !cancelled; i++) {
				inFlight.acquire();
				ingest.acceptAsync(event(id, i, random, data)).whenComplete((ok, error) -> {
					(Boolean.TRUE.equals(ok) ? accepted : notAccepted).incrementAndGet();
					inFlight.release();
				});
				sent.incrementAndGet();
			}
			inFlight.acquire(IN_FLIGHT);
			sendSeconds = seconds(startedNanos);
			state = "CATCHING_UP";

			// 큐에 기다리는 건이 없어질 때까지 지켜본다.
			long deadline = System.currentTimeMillis() + CATCH_UP_TIMEOUT_MS;
			while (true) {
				long waiting = queueStats.read().waiting();
				applied = Math.max(0, accepted.get() - waiting);
				if (waiting == 0) {
					break;
				}
				if (System.currentTimeMillis() > deadline) {
					state = "TIMED_OUT";
					return;
				}
				Thread.sleep(200);
			}
			totalSeconds = seconds(startedNanos);
			// 끝나면 이번에 보낸 event_id가 DB에 몇 건 기록됐는지 실제로 센다.
			applied = jdbc.sql("SELECT count(*) FROM processed_events WHERE event_id LIKE :prefix")
				.param("prefix", "bulk-" + id + "-%")
				.query(Long.class)
				.single();
			state = "DONE";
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

	private UsageEvent event(long id, int i, Random random, Recorded data) {
		// 고객 두 곳이 전체의 절반쯤을 쓴다 (docs/05-scenario-data.md 3장).
		double pick = random.nextDouble();
		int tenant = pick < 0.30 ? 1 : pick < 0.50 ? 2 : 3 + random.nextInt(TENANTS - 2);
		long input;
		long output;
		boolean large;
		if (data != null) {
			int row = i % data.requestTokens().length;
			input = data.requestTokens()[row];
			output = data.responseTokens()[row];
			large = data.largeModel()[row];
		}
		else {
			large = random.nextDouble() < 0.15;
			input = 20 + (long) Math.min(8000, Math.exp(5.5 + random.nextGaussian()));
			output = random.nextDouble() < 0.03 ? 0 : 1 + (long) Math.min(4000, Math.exp(4.5 + random.nextGaussian()));
		}
		// 응답 토큰이 0인 호출은 실패한 호출이다. 기록하되 청구하지 않는다 (C-21, C-22).
		boolean failed = output == 0;
		Instant completed = clock.instant();
		Instant started = completed.minusMillis(300 + random.nextInt(8000));
		return new UsageEvent("v1", "bulk-" + id + "-" + i, "vt_%04d".formatted(tenant), large ? "4-hydrogen" : "neon",
				new UsageEvent.Usage(input, output), started, completed,
				failed ? UsageEvent.Status.FAILED : UsageEvent.Status.SUCCEEDED, null, null);
	}

	/** 파일은 처음 쓸 때 한 번 읽는다. 열: Timestamp, Model, Request tokens, Response tokens, Total tokens, Log Type */
	private synchronized Recorded recorded() {
		if (recordedLoaded) {
			return recorded;
		}
		recordedLoaded = true;
		if (dataFile == null || !Files.isRegularFile(dataFile)) {
			log.warn("demo data file {} not found, bulk runs use generated values", dataFile);
			return null;
		}
		int[] request = new int[1 << 20];
		int[] response = new int[1 << 20];
		boolean[] large = new boolean[1 << 20];
		int n = 0;
		try (BufferedReader reader = Files.newBufferedReader(dataFile, StandardCharsets.UTF_8)) {
			reader.readLine();
			for (String line = reader.readLine(); line != null; line = reader.readLine()) {
				String[] cols = line.split(",");
				if (cols.length < 4) {
					continue;
				}
				if (n == request.length) {
					request = Arrays.copyOf(request, n * 2);
					response = Arrays.copyOf(response, n * 2);
					large = Arrays.copyOf(large, n * 2);
				}
				request[n] = Integer.parseInt(cols[2].trim());
				response[n] = Integer.parseInt(cols[3].trim());
				large[n] = cols[1].trim().equals("GPT-4");
				n++;
			}
		}
		catch (Exception e) {
			log.error("could not read demo data file {}, bulk runs use generated values", dataFile, e);
			return null;
		}
		log.info("loaded {} recorded calls from {}", n, dataFile);
		recorded = n == 0 ? null
				: new Recorded(Arrays.copyOf(request, n), Arrays.copyOf(response, n), Arrays.copyOf(large, n));
		return recorded;
	}

	private static double seconds(long startedNanos) {
		return Math.round((System.nanoTime() - startedNanos) / 1e7) / 100.0;
	}
}
