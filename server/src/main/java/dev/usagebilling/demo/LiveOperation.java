package dev.usagebilling.demo;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

import dev.usagebilling.billing.PeriodService;
import dev.usagebilling.event.UsageEvent;
import dev.usagebilling.ingest.IngestService;
import dev.usagebilling.overview.QueueStats;
import dev.usagebilling.reconcile.ReconciliationService;
import dev.usagebilling.worker.UsageWorker;
import dev.usagebilling.worker.WorkerGroup;

/**
 * 시연용 "운영 중이라면". 지난 한 달을 몇 분으로 줄여, 운영 중에 겪는 일을 차례로 일으킨다.
 * 연출이 아니다. 이벤트는 모두 수집 경로로 들어가 큐와 워커와 DB를 지나고, 마감과 대사도 평소의 것을 그대로 부른다.
 * 평소 트래픽의 시각과 토큰 수는 실제 호출 기록(BurstGPT)의 첫 30일에서 일정한 간격으로 뽑는다.
 */
@Component
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true")
public class LiveOperation {

	/** 한 번에 보내는 이벤트의 상한. 디스크를 지키기 위한 것이다. */
	public static final int MAX_EVENTS = 120_000;

	private static final Logger log = LoggerFactory.getLogger(LiveOperation.class);
	private static final long MONTH_SECONDS = 30L * 24 * 3600;
	private static final long REAL_MILLIS = 90_000;
	private static final int BASELINE = 30_000;
	private static final int PEAK = 80_000;
	private static final int RESEND = 300;
	private static final int LATE = 20;
	private static final int TENANTS = 30;
	private static final int IN_FLIGHT = 5000;
	private static final int PEAK_DAY = 10;
	private static final int REVIVE_DAY = 16;
	private static final int RESEND_DAY = 22;

	public record Step(String key, String title, String state, String result) {
	}

	/**
	 * @param state RUNNING, PAUSED, DONE, STOPPED(끝내기를 누름), BLOCKED(시스템이 거절해 더 나아가지 못함), FAILED
	 * @param month 이번에 운영하는 달
	 * @param day 지금 그 달의 며칠째인지 (1~30)
	 * @param line 지금 일어나는 일 한 줄
	 */
	public record Status(long runId, String state, String month, int day, String line, long sent, long notAccepted,
			int maxEvents, long realSeconds, String source, List<Step> steps, List<String> reasons) {
	}

	private final IngestService ingest;
	private final JdbcClient jdbc;
	private final DataSource dataSource;
	private final QueueStats queueStats;
	private final Clock clock;
	private final Path dataFile;
	private final BulkSender bulk;
	private final ObjectProvider<WorkerGroup> workers;
	private final ObjectProvider<PeriodService> periods;
	private final ObjectProvider<ReconciliationService> reconciliation;

	private volatile long runId;
	private volatile String state;
	private volatile String month;
	private volatile int day;
	private volatile String line;
	private volatile String source;
	private volatile boolean paused;
	private volatile boolean cancelled;
	private volatile List<String> reasons = List.of();
	private final AtomicLong sent = new AtomicLong();
	private final AtomicLong notAccepted = new AtomicLong();
	private final List<Step> steps = new ArrayList<>();
	private UsageWorker killedByMe;

	public LiveOperation(IngestService ingest, JdbcClient jdbc, DataSource dataSource, QueueStats queueStats, Clock clock,
			BulkSender bulk, ObjectProvider<WorkerGroup> workers, ObjectProvider<PeriodService> periods,
			ObjectProvider<ReconciliationService> reconciliation, @Value("${app.demo.data-file:}") String dataFile) {
		this.ingest = ingest;
		this.jdbc = jdbc;
		this.dataSource = dataSource;
		this.queueStats = queueStats;
		this.clock = clock;
		this.bulk = bulk;
		this.workers = workers;
		this.periods = periods;
		this.reconciliation = reconciliation;
		this.dataFile = DemoData.resolve(dataFile);
	}

	public boolean isActive() {
		return "RUNNING".equals(state) || "PAUSED".equals(state);
	}

	/** @return 시작하지 못했으면 그 이유. 시작했으면 null. */
	public synchronized String start() {
		if (isActive()) {
			return "이미 운영 시나리오가 돌고 있습니다";
		}
		if (bulk.isActive()) {
			return "대량 전송이 끝난 뒤에 시작할 수 있습니다";
		}
		if (periods.getIfAvailable() == null || reconciliation.getIfAvailable() == null) {
			return "이 프로세스에는 마감과 대사 역할이 켜져 있지 않습니다";
		}
		seedPrices();
		String picked = pickMonth();
		if (picked == null) {
			return "마감하지 않은 지난 달이 남아 있지 않습니다. 운영 시나리오는 돌 때마다 지난 달 하나를 마감합니다. "
					+ "\"완전 초기화\"를 하면 다시 쓸 수 있습니다";
		}
		runId = clock.millis();
		month = picked;
		day = 1;
		line = "준비 중";
		paused = false;
		cancelled = false;
		reasons = List.of();
		sent.set(0);
		notAccepted.set(0);
		killedByMe = null;
		synchronized (steps) {
			steps.clear();
			steps.add(new Step("normal", "평소처럼 사용량이 들어옴", "WAITING", null));
			steps.add(new Step("peak", "피크가 와서 큐가 차오름", "WAITING", null));
			steps.add(new Step("failover", "워커 한 대가 죽고 다른 워커가 이어받음", "WAITING", null));
			steps.add(new Step("revive", "죽은 워커가 되살아남", "WAITING", null));
			steps.add(new Step("duplicate", "같은 이벤트가 다시 오지만 막힘", "WAITING", null));
			steps.add(new Step("reconcile", "원본과 집계를 대사", "WAITING", null));
			steps.add(new Step("close", "월 마감과 청구서", "WAITING", null));
			steps.add(new Step("late", "늦게 온 사용량은 다음 달로", "WAITING", null));
		}
		state = "RUNNING";
		long id = runId;
		Thread.ofPlatform().name("live-operation").daemon().start(() -> run(id));
		return null;
	}

	public void pause() {
		if ("RUNNING".equals(state)) {
			paused = true;
			state = "PAUSED";
		}
	}

	public void resume() {
		if ("PAUSED".equals(state)) {
			paused = false;
			state = "RUNNING";
		}
	}

	/** 끝낸다. 이미 접수된 이벤트는 그대로 처리되고, 시나리오가 죽인 워커는 되살린다. */
	public void stop() {
		cancelled = true;
		paused = false;
	}

	public Status status() {
		if (state == null) {
			return null;
		}
		List<Step> copy;
		synchronized (steps) {
			copy = List.copyOf(steps);
		}
		return new Status(runId, state, month, day, line, sent.get(), notAccepted.get(), MAX_EVENTS,
				(clock.millis() - runId) / 1000, source, copy, reasons);
	}

	/** 지난 시나리오의 표시를 지운다. */
	public void forget() {
		if (!isActive()) {
			state = null;
		}
	}

	// ------------------------------------------------------------------ 진행

	private static final class Stopped extends RuntimeException {
	}

	private void run(long id) {
		try {
			YearMonth ym = YearMonth.parse(month);
			Instant monthStart = ym.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
			ensureTenants();
			List<int[]> rows = sample();
			List<UsageEvent> first = new ArrayList<>();
			Set<Integer> done = new HashSet<>();

			begin("normal");
			long startedAt = System.currentTimeMillis();
			long shift = 0;
			for (int i = 0; i < rows.size(); i++) {
				int[] row = rows.get(i);
				long due = startedAt + shift + row[0] * REAL_MILLIS / MONTH_SECONDS;
				shift += waitUntil(due);
				day = (int) Math.min(30, row[0] / 86400 + 1);
				line = month + " " + day + "일째. 평소처럼 사용량이 들어오고 있습니다";
				UsageEvent event = event("live-" + id + "-n" + i, i, row, monthStart.plusSeconds(row[0]));
				if (first.size() < RESEND) {
					first.add(event);
				}
				send(event);

				long before = System.currentTimeMillis();
				if (day >= PEAK_DAY && done.add(PEAK_DAY)) {
					peakAndFailover(id, rows, monthStart);
				}
				if (day >= REVIVE_DAY && done.add(REVIVE_DAY)) {
					revive();
				}
				if (day >= RESEND_DAY && done.add(RESEND_DAY)) {
					resend(first);
				}
				shift += System.currentTimeMillis() - before;
			}
			finish("normal", "실제 호출 기록에서 뽑은 " + n(rows.size()) + "건을 한 달의 흐름대로 보냄");
			// 이벤트가 적어 건너뛴 단계가 있으면 여기서 한다.
			if (done.add(PEAK_DAY)) {
				peakAndFailover(id, rows, monthStart);
			}
			if (done.add(REVIVE_DAY)) {
				revive();
			}
			if (done.add(RESEND_DAY)) {
				resend(first);
			}

			day = 30;
			line = "한 달이 끝났습니다. 워커와 원본 보관소가 끝까지 읽기를 기다립니다";
			waitCaughtUp(180_000);

			begin("reconcile");
			line = "원본을 다시 더해 집계와 맞는지 봅니다";
			ReconciliationService recon = reconciliation.getObject();
			long events = 0;
			List<String> wrong = new ArrayList<>();
			for (LocalDate date : recon.dates()) {
				checkpoint();
				ReconciliationService.Result r = recon.run(date);
				events += r.archiveEvents();
				if (!r.status().equals("MATCHED")) {
					wrong.add(date + " 도착분이 " + r.diffCount() + "곳에서 다릅니다");
				}
			}
			if (!wrong.isEmpty()) {
				block("reconcile", "원본과 집계가 다릅니다. 마감하지 않습니다", wrong);
				return;
			}
			finish("reconcile", "원본 " + n(events) + "건을 다시 더한 값이 집계와 같음");

			begin("close");
			line = month + "을 마감합니다";
			PeriodService.CloseResult closed = periods.getObject().close(month);
			if (!closed.closed()) {
				block("close", "시스템이 마감을 거절했습니다", closed.reasons());
				return;
			}
			finish("close", "청구서 " + closed.invoices() + "장, 합계 " + n(closed.invoicedTotal().longValue()) + "원");

			begin("late");
			line = "마감한 " + month + "에 쓴 사용량 " + LATE + "건이 늦게 도착합니다";
			Instant lateAt = monthStart.plusSeconds(27L * 86400);
			for (int i = 0; i < LATE; i++) {
				send(event("live-" + id + "-l" + i, i, new int[] { 0, 800, 200, 0 }, lateAt.plusSeconds(i * 60L)));
			}
			drainSends();
			waitCaughtUp(60_000);
			String carriedTo = jdbc.sql("""
					SELECT string_agg(DISTINCT billing_period_id, ', ') FROM usage_sharded
					 WHERE period_id = :m AND billing_period_id <> :m AND tenant_id LIKE 'op\\_%'
					""").param("m", month).query(String.class).optional().orElse(null);
			finish("late", carriedTo == null ? "이월된 사용량을 찾지 못함"
					: LATE + "건이 " + month + "의 사용량으로 기록되고 " + carriedTo + " 청구로 넘어감. 마감한 청구서는 그대로");

			line = "한 달의 운영이 끝났습니다";
			state = "DONE";
		}
		catch (Stopped e) {
			line = "끝내기를 눌러 멈췄습니다. 이미 접수된 이벤트는 그대로 처리됩니다";
			state = "STOPPED";
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			state = "FAILED";
		}
		catch (Exception e) {
			log.error("live operation {} stopped by error", id, e);
			line = "오류로 멈췄습니다: " + e.getMessage();
			state = "FAILED";
		}
		finally {
			// 시나리오가 죽인 워커는 어떻게 끝나든 되살려 둔다.
			UsageWorker w = killedByMe;
			if (w != null && !w.isRunning()) {
				w.start();
			}
			synchronized (steps) {
				steps.replaceAll(s -> s.state().equals("RUNNING") && !"BLOCKED".equals(state)
						? new Step(s.key(), s.title(), "WAITING", s.result()) : s);
			}
		}
	}

	/** 피크를 한꺼번에 보내고, 그 와중에 워커 한 대를 죽인다. */
	private void peakAndFailover(long id, List<int[]> rows, Instant monthStart) throws Exception {
		begin("peak");
		line = month + " " + day + "일째. 피크입니다. 평소의 수십 배가 한꺼번에 들어옵니다";
		WorkerGroup group = workers.getIfAvailable();
		UsageWorker victim = group != null && group.workers().size() > 1 ? group.workers().get(1) : null;
		Instant at = monthStart.plusSeconds((PEAK_DAY - 1) * 86400L + 13 * 3600);
		long killedAtMillis = 0;
		long maxWaiting = 0;
		long peakStart = System.currentTimeMillis();
		for (int i = 0; i < PEAK; i++) {
			checkpoint();
			int[] row = rows.get(i % rows.size());
			send(event("live-" + id + "-p" + i, i, row, at.plusMillis(i / 20)));
			if (i == PEAK / 4 && victim != null && victim.isRunning()) {
				begin("failover");
				victim.kill();
				killedByMe = victim;
				killedAtMillis = System.currentTimeMillis();
				line = "피크 도중에 " + subject(victim) + " 죽었습니다. 맡던 구역은 주인이 없습니다";
			}
			if (i % 5000 == 0) {
				maxWaiting = Math.max(maxWaiting, queueStats.read().waiting());
			}
		}
		drainSends();
		double sendSeconds = (System.currentTimeMillis() - peakStart) / 1000.0;
		if (victim == null) {
			skip("failover", "워커가 한 대뿐이라 건너뜀");
		}
		// 큐가 죽은 워커의 구역을 넘길 때까지, 그리고 쌓인 것을 다 읽을 때까지 지켜본다.
		Double takeoverSeconds = null;
		long deadline = System.currentTimeMillis() + 180_000;
		while (true) {
			checkpoint();
			QueueStats.Queue queue = queueStats.read();
			maxWaiting = Math.max(maxWaiting, queue.waiting());
			if (victim != null && takeoverSeconds == null && owned(group) == queue.partitions().size()) {
				takeoverSeconds = (System.currentTimeMillis() - killedAtMillis) / 1000.0;
				finish("failover", subject(victim) + " 죽고 " + String.format("%.1f", takeoverSeconds)
						+ "초 뒤 남은 워커가 구역을 이어받음");
				line = "남은 워커가 구역을 이어받아 쌓인 것을 따라잡고 있습니다";
			}
			if (queue.waiting() == 0 && (victim == null || takeoverSeconds != null)) {
				break;
			}
			if (System.currentTimeMillis() > deadline) {
				throw new IllegalStateException("피크 뒤 3분이 지나도 큐가 비지 않았습니다");
			}
			Thread.sleep(250);
		}
		finish("peak", n(PEAK) + "건을 " + String.format("%.1f", sendSeconds) + "초에 접수. 큐에 최대 " + n(maxWaiting)
				+ "건까지 쌓였다가 모두 반영됨");
	}

	private void revive() throws Exception {
		UsageWorker w = killedByMe;
		if (w == null) {
			skip("revive", "죽은 워커가 없어 건너뜀");
			return;
		}
		begin("revive");
		line = month + " " + day + "일째. " + label(w) + "을 다시 켭니다";
		w.start();
		long startedAt = System.currentTimeMillis();
		while (w.assignedPartitions().isEmpty() && System.currentTimeMillis() - startedAt < 60_000) {
			checkpoint();
			Thread.sleep(250);
		}
		finish("revive", w.assignedPartitions().isEmpty() ? label(w) + "을 켰지만 아직 구역을 받지 못함"
				: subject(w) + " 구역 " + w.assignedPartitions() + "을(를) 다시 맡음");
	}

	/** 이미 보낸 이벤트를 같은 event_id로 다시 보낸다. */
	private void resend(List<UsageEvent> first) throws Exception {
		begin("duplicate");
		line = month + " " + day + "일째. 앞서 보낸 이벤트 " + first.size() + "건이 같은 event_id로 다시 옵니다";
		drainSends();
		waitCaughtUp(60_000);
		long before = queueStats.read().duplicates();
		for (UsageEvent event : first) {
			send(event);
		}
		drainSends();
		waitCaughtUp(60_000);
		long blocked = queueStats.read().duplicates() - before;
		finish("duplicate", first.size() + "건을 다시 보냈고 " + n(blocked) + "건이 중복으로 걸러짐. 합계는 그대로");
	}

	// ------------------------------------------------------------------ 보내기와 기다리기

	private final Semaphore inFlight = new Semaphore(IN_FLIGHT);

	private void send(UsageEvent event) throws InterruptedException {
		if (sent.get() >= MAX_EVENTS) {
			throw new IllegalStateException("한 번에 보내는 상한 " + n(MAX_EVENTS) + "건을 넘었습니다");
		}
		inFlight.acquire();
		ingest.acceptAsync(event).whenComplete((ok, error) -> {
			if (!Boolean.TRUE.equals(ok)) {
				notAccepted.incrementAndGet();
			}
			inFlight.release();
		});
		sent.incrementAndGet();
	}

	/** 보낸 것이 모두 접수 확인을 받을 때까지 기다린다. */
	private void drainSends() throws InterruptedException {
		inFlight.acquire(IN_FLIGHT);
		inFlight.release(IN_FLIGHT);
	}

	private void waitCaughtUp(long timeoutMillis) throws Exception {
		drainSends();
		long deadline = System.currentTimeMillis() + timeoutMillis;
		ReconciliationService recon = reconciliation.getObject();
		while (true) {
			checkpoint();
			String notReady = recon.notReadyReason();
			if (notReady == null) {
				return;
			}
			if (System.currentTimeMillis() > deadline) {
				throw new IllegalStateException(notReady);
			}
			Thread.sleep(250);
		}
	}

	/** @return 멈춤 때문에 더 기다린 시간(밀리초) */
	private long waitUntil(long dueMillis) throws InterruptedException {
		long extra = 0;
		while (true) {
			long pausedFor = checkpoint();
			extra += pausedFor;
			long wait = dueMillis + extra - System.currentTimeMillis();
			if (wait <= 0) {
				return extra;
			}
			Thread.sleep(Math.min(wait, 100));
		}
	}

	/** 끝내기를 눌렀으면 멈추고, 멈춤 상태면 풀릴 때까지 기다린다. @return 멈춰 있던 시간(밀리초) */
	private long checkpoint() throws InterruptedException {
		long startedAt = System.currentTimeMillis();
		boolean waited = false;
		while (paused && !cancelled) {
			waited = true;
			Thread.sleep(100);
		}
		if (cancelled) {
			throw new Stopped();
		}
		return waited ? System.currentTimeMillis() - startedAt : 0;
	}

	private static int owned(WorkerGroup group) {
		Set<Integer> owned = new HashSet<>();
		for (UsageWorker w : group.workers()) {
			if (w.isRunning()) {
				owned.addAll(w.assignedPartitions());
			}
		}
		return owned.size();
	}

	private String label(UsageWorker w) {
		WorkerGroup group = workers.getIfAvailable();
		return "워커 " + (group == null ? "" : group.workers().indexOf(w) + 1);
	}

	/** "워커 2가", "워커 3이"처럼 번호의 읽는 소리에 맞춰 조사를 붙인다. */
	private String subject(UsageWorker w) {
		WorkerGroup group = workers.getIfAvailable();
		int number = group == null ? 0 : group.workers().indexOf(w) + 1;
		return label(w) + ("013678".indexOf(Character.forDigit(number % 10, 10)) >= 0 ? "이" : "가");
	}

	// ------------------------------------------------------------------ 단계 표시

	private void begin(String key) {
		set(key, "RUNNING", null);
	}

	private void finish(String key, String result) {
		set(key, "DONE", result);
	}

	private void skip(String key, String result) {
		set(key, "SKIPPED", result);
	}

	private void block(String key, String message, List<String> why) {
		set(key, "BLOCKED", message);
		reasons = List.copyOf(why);
		line = message;
		state = "BLOCKED";
	}

	private void set(String key, String stepState, String result) {
		synchronized (steps) {
			steps.replaceAll(s -> s.key().equals(key) ? new Step(s.key(), s.title(), stepState, result) : s);
		}
	}

	// ------------------------------------------------------------------ 준비

	/** 가장 가까운 지난 달부터 거슬러 올라가며, 유예가 끝났고 아직 마감하지 않았고 단가가 있는 달을 고른다. */
	private String pickMonth() {
		Instant now = clock.instant();
		Instant firstPrice = jdbc.sql("SELECT min(effective_from) FROM price_versions")
			.query((rs, n) -> rs.getTimestamp(1))
			.single()
			.toInstant();
		YearMonth candidate = YearMonth.from(now.atOffset(ZoneOffset.UTC)).minusMonths(1);
		for (int i = 0; i < 24; i++, candidate = candidate.minusMonths(1)) {
			Instant start = candidate.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
			Instant graceUntil = candidate.plusMonths(1).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC).plusSeconds(7200);
			if (start.isBefore(firstPrice)) {
				return null;
			}
			if (now.isBefore(graceUntil)) {
				continue;
			}
			boolean closed = jdbc.sql("SELECT count(*) FROM billing_periods WHERE period_id = :id AND status = 'CLOSED'")
				.param("id", candidate.toString())
				.query(Long.class)
				.single() > 0;
			if (!closed) {
				return candidate.toString();
			}
		}
		return null;
	}

	private void seedPrices() {
		long seeded = jdbc.sql("SELECT count(*) FROM tenants WHERE tenant_id = 'tenant_A'").query(Long.class).single();
		if (seeded == 0) {
			new ResourceDatabasePopulator(new ClassPathResource("demo/answer-table/seed.sql")).execute(dataSource);
		}
	}

	private void ensureTenants() {
		for (int t = 1; t <= TENANTS; t++) {
			jdbc.sql("INSERT INTO tenants (tenant_id, name) VALUES (:id, :name) ON CONFLICT DO NOTHING")
				.param("id", "op_%02d".formatted(t))
				.param("name", "운영 고객 " + t)
				.update();
		}
	}

	/** 고객 두 곳이 전체의 절반쯤을 쓴다 (docs/05-scenario-data.md 3장). 같은 번호는 늘 같은 고객이다. */
	private static String tenantOf(int i) {
		int pick = Math.floorMod(i * 7919, 100);
		int tenant = pick < 30 ? 1 : pick < 50 ? 2 : 3 + Math.floorMod(i * 104729, TENANTS - 2);
		return "op_%02d".formatted(tenant);
	}

	/** @param row {그 달이 시작된 뒤의 초, 입력 토큰, 출력 토큰, 큰 모델이면 1} */
	private static UsageEvent event(String eventId, int i, int[] row, Instant startedAt) {
		// 응답 토큰이 0인 호출은 실패한 호출이다. 기록하되 청구하지 않는다 (C-21, C-22).
		boolean failed = row[2] == 0;
		return new UsageEvent("v1", eventId, tenantOf(i), row[3] == 1 ? "4-hydrogen" : "neon",
				new UsageEvent.Usage(row[1], row[2]), startedAt, startedAt.plusSeconds(1 + i % 8),
				failed ? UsageEvent.Status.FAILED : UsageEvent.Status.SUCCEEDED, null, null);
	}

	/**
	 * 실제 호출 기록의 첫 30일에서 일정한 간격으로 뽑는다. 시각은 기록의 것을 그대로 써서 하루와 한 주의 흐름이 남는다.
	 * 파일이 없으면 고르게 퍼진 값을 만들어 쓴다.
	 */
	private List<int[]> sample() {
		List<int[]> all = new ArrayList<>();
		if (dataFile != null && Files.isRegularFile(dataFile)) {
			try (BufferedReader reader = Files.newBufferedReader(dataFile, StandardCharsets.UTF_8)) {
				reader.readLine();
				for (String text = reader.readLine(); text != null; text = reader.readLine()) {
					String[] cols = text.split(",");
					if (cols.length < 4) {
						continue;
					}
					int at = (int) Double.parseDouble(cols[0].trim());
					if (at >= MONTH_SECONDS) {
						break;
					}
					all.add(new int[] { at, Integer.parseInt(cols[2].trim()), Integer.parseInt(cols[3].trim()),
							cols[1].trim().equals("GPT-4") ? 1 : 0 });
				}
			}
			catch (Exception e) {
				log.error("could not read demo data file {}", dataFile, e);
				all.clear();
			}
		}
		if (all.isEmpty()) {
			source = "만들어 낸 값 (BurstGPT 파일 없음)";
			List<int[]> made = new ArrayList<>();
			for (int i = 0; i < BASELINE; i++) {
				made.add(new int[] { (int) (i * MONTH_SECONDS / BASELINE), 200 + i % 900, i % 33 == 0 ? 0 : 50 + i % 400,
						i % 7 == 0 ? 1 : 0 });
			}
			return made;
		}
		int every = Math.max(1, all.size() / BASELINE);
		List<int[]> picked = new ArrayList<>();
		for (int i = 0; i < all.size() && picked.size() < BASELINE; i += every) {
			picked.add(all.get(i));
		}
		source = "BurstGPT 실제 호출 기록(CC BY 4.0)의 첫 30일" + (DemoData.isSample(dataFile) ? " 표본 " : " ") + n(all.size()) + "줄에서 " + every + "줄마다 한 줄 (고객은 가상 배정)";
		return picked;
	}

	private static String n(long value) {
		return String.format("%,d", value);
	}
}
