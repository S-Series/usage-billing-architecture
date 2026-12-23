package dev.usagebilling.idle;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.stereotype.Component;

import com.zaxxer.hikari.HikariDataSource;

import dev.usagebilling.archive.Archiver;
import dev.usagebilling.archive.RawArchive;
import dev.usagebilling.demo.BulkSender;
import dev.usagebilling.demo.LiveOperation;
import dev.usagebilling.overview.QueueStats;
import dev.usagebilling.worker.WorkerGroup;

/**
 * 쉬기. 사람의 요청이 한동안 없고 하던 일도 없으면 큐와 DB로 나가는 연결을 모두 닫는다.
 * 바깥으로 나가는 통신이 없어야 재워 주는 곳에 올렸을 때, 워커가 큐를 계속 읽어 영영 깨어 있는 일을 막는다.
 * 요청이 오면 다시 연다. 워커는 DB의 책갈피부터 이어 읽으므로 쉬는 동안 들어온 것도 빠지거나 두 번 세지 않는다.
 * APP_IDLE_REST_MINUTES 가 0(기본)이면 쉬지 않는다.
 */
@Component
public class IdleRest implements DisposableBean {

	private static final Logger log = LoggerFactory.getLogger(IdleRest.class);

	private final Duration after;
	private final Clock clock = Clock.systemUTC();
	private final ObjectProvider<WorkerGroup> workers;
	private final ObjectProvider<Archiver> archiver;
	private final ObjectProvider<LiveOperation> live;
	private final ObjectProvider<BulkSender> bulk;
	private final ProducerFactory<String, String> producers;
	private final QueueStats queue;
	private final RawArchive archive;
	private final JdbcClient jdbc;
	private final DataSource dataSource;
	@org.springframework.beans.factory.annotation.Autowired
	private ObjectProvider<dev.usagebilling.demo.AutoReset> autoReset;

	private final AtomicInteger inFlight = new AtomicInteger();
	private final ScheduledExecutorService timer;
	private volatile Instant lastUse = Instant.now();
	private volatile boolean resting;

	public IdleRest(@Value("${app.idle-rest-minutes:0}") double minutes, ObjectProvider<WorkerGroup> workers,
			ObjectProvider<Archiver> archiver, ObjectProvider<LiveOperation> live, ObjectProvider<BulkSender> bulk,
			ProducerFactory<String, String> producers, QueueStats queue, RawArchive archive, JdbcClient jdbc,
			DataSource dataSource) {
		this.after = Duration.ofMillis((long) (minutes * 60_000));
		this.workers = workers;
		this.archiver = archiver;
		this.live = live;
		this.bulk = bulk;
		this.producers = producers;
		this.queue = queue;
		this.archive = archive;
		this.jdbc = jdbc;
		this.dataSource = dataSource;
		if (after.isZero() || after.isNegative()) {
			this.timer = null;
			return;
		}
		this.timer = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "idle-rest");
			t.setDaemon(true);
			return t;
		});
		long every = Math.max(1_000, Math.min(30_000, after.toMillis() / 4));
		timer.scheduleWithFixedDelay(this::check, every, every, TimeUnit.MILLISECONDS);
	}

	public boolean enabled() {
		return timer != null;
	}

	public boolean resting() {
		return resting;
	}

	/** 요청 하나가 들어왔다. 쉬고 있었으면 먼저 깨운다. */
	public void requestStarted() {
		inFlight.incrementAndGet();
		lastUse = clock.instant();
		if (resting) {
			wake();
		}
	}

	public void requestFinished() {
		inFlight.decrementAndGet();
		lastUse = clock.instant();
	}

	private void check() {
		try {
			if (!resting && Duration.between(lastUse, clock.instant()).compareTo(after) >= 0) {
				String busy = tryRest();
				if (busy != null) {
					log.info("not resting yet: {}", busy);
				}
			}
		}
		catch (Exception e) {
			log.warn("idle check failed: {}", e.toString());
		}
	}

	/** 쉴 수 있으면 쉰다. @return 쉬었으면 null, 못 쉬었으면 그 이유. */
	public synchronized String tryRest() throws Exception {
		if (resting) {
			return null;
		}
		String busy = busy();
		if (busy != null) {
			return busy;
		}
		workers.ifAvailable(WorkerGroup::stop);
		archiver.ifAvailable(Archiver::stop);
		producers.reset();
		queue.close();
		resting = true;
		if (dataSource instanceof HikariDataSource hikari && hikari.getHikariPoolMXBean() != null) {
			hikari.getHikariPoolMXBean().softEvictConnections();
		}
		log.info("resting: queue and database connections closed after {} without requests", after);
		// 닫는 사이에 요청이 들어왔으면 바로 다시 연다.
		if (inFlight.get() > 0) {
			wake();
		}
		return null;
	}

	/** 하던 일이 남아 있으면 그 이유. 없으면 null. */
	private String busy() throws Exception {
		if (inFlight.get() > 0) {
			return "처리 중인 요청이 있다";
		}
		dev.usagebilling.demo.AutoReset auto = autoReset.getIfAvailable();
		if (auto != null && auto.holdsRest()) {
			return "시연 데이터의 자동 초기화를 먼저 한다";
		}
		LiveOperation operation = live.getIfAvailable();
		if (operation != null && operation.isActive()) {
			return "운영 시나리오가 돌고 있다";
		}
		BulkSender sender = bulk.getIfAvailable();
		if (sender != null && sender.isActive()) {
			return "대량 전송이 끝나지 않았다";
		}
		QueueStats.Queue now = queue.read();
		if (now.waiting() > 0) {
			return "아직 반영하지 않은 이벤트가 " + now.waiting() + "건 있다";
		}
		if (archiver.getIfAvailable() != null) {
			long behind = 0;
			for (QueueStats.Partition p : now.partitions()) {
				behind += Math.max(0, p.endOffset() - archive.nextOffset(p.partition()));
			}
			if (behind > 0) {
				return "아직 보관하지 않은 원본이 " + behind + "건 있다";
			}
		}
		long money = jdbc.sql("""
				SELECT (SELECT count(*) FROM payments WHERE status = 'CONFIRMING')
				     + (SELECT count(*) FROM refunds WHERE status = 'REQUESTED')
				""").query(Long.class).single();
		if (money > 0) {
			return "끝나지 않은 결제 확정이나 환불이 " + money + "건 있다";
		}
		return null;
	}

	/** 다시 연다. 보내는 쪽과 조회용 연결은 처음 쓸 때 스스로 다시 만들어진다. */
	public synchronized void wake() {
		if (!resting) {
			return;
		}
		resting = false;
		archiver.ifAvailable(Archiver::start);
		workers.ifAvailable(WorkerGroup::start);
		log.info("awake: workers and archiver started again");
	}

	@Override
	public void destroy() {
		if (timer != null) {
			timer.shutdownNow();
		}
	}
}
