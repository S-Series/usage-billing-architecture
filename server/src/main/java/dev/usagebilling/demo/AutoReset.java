package dev.usagebilling.demo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import dev.usagebilling.idle.IdleRest;
import dev.usagebilling.overview.QueueStats;

/**
 * 시연 데이터의 자동 초기화. 여러 사람이 드나드는 곳에 올렸을 때 앞사람이 남긴 데이터가 쌓이지 않게 한다.
 * <ul>
 * <li>시연이 끝나고(데이터를 바꾼 마지막 동작이 끝나고) 정해 둔 시간이 지나면 초기화한다. 그 뒤로는 다음 시연이 있기 전까지 다시 하지 않는다.</li>
 * <li>쌓인 양이 정해 둔 한도를 넘으면 시간을 기다리지 않고 초기화한다.</li>
 * <li>운영 시나리오를 돌릴 지난 달이 남아 있지 않으면 시작하기 전에 초기화한다.</li>
 * </ul>
 * 시나리오, 대량 전송, 반영하지 않은 이벤트, 끝나지 않은 결제 확정과 환불이 있으면 끝날 때까지 기다린다.
 * APP_AUTO_RESET_MINUTES 가 0(기본)이면 아무 것도 하지 않는다.
 */
@Component
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true")
public class AutoReset implements DisposableBean {

	private static final Logger log = LoggerFactory.getLogger(AutoReset.class);
	private static final Duration PERSIST_EVERY = Duration.ofSeconds(30);
	/** 초기화가 이만큼 넘게 밀리면 쉬기를 더 붙잡지 않는다. 밀린 초기화는 다음에 켜질 때 한다. */
	private static final Duration HOLD_REST = Duration.ofMinutes(5);

	private final Duration after;
	private final long maxEvents;
	private final long maxDbMb;
	private final Clock clock = Clock.systemUTC();
	private final JdbcClient jdbc;
	private final DemoReset reset;
	private final LiveOperation live;
	private final BulkSender bulk;
	private final QueueStats queue;
	private final ObjectProvider<IdleRest> rest;
	private final ScheduledExecutorService timer;
	private volatile boolean dirty;
	private volatile Instant lastChange;
	private volatile Instant lastReset;
	private volatile Instant persistedAt = Instant.MIN;
	private volatile String waitingFor;
	private volatile long resets;

	public AutoReset(@Value("${app.demo.auto-reset-minutes:0}") double minutes,
			@Value("${app.demo.auto-reset-max-events:0}") long maxEvents,
			@Value("${app.demo.auto-reset-max-db-mb:0}") long maxDbMb, JdbcClient jdbc, DemoReset reset,
			LiveOperation live, BulkSender bulk, QueueStats queue, ObjectProvider<IdleRest> rest) {
		this.after = Duration.ofMillis((long) (minutes * 60_000));
		this.maxEvents = maxEvents;
		this.maxDbMb = maxDbMb;
		this.jdbc = jdbc;
		this.reset = reset;
		this.live = live;
		this.bulk = bulk;
		this.queue = queue;
		this.rest = rest;
		this.lastChange = clock.instant();
		if (!enabled()) {
			this.timer = null;
			return;
		}
		// 꺼지기 전에 못 한 초기화가 있으면 이어서 한다.
		jdbc.sql("SELECT dirty, last_change_at, last_reset_at FROM demo_state WHERE id = 1").query((rs, n) -> {
			dirty = rs.getBoolean(1);
			OffsetDateTime changed = rs.getObject(2, OffsetDateTime.class);
			OffsetDateTime done = rs.getObject(3, OffsetDateTime.class);
			lastChange = changed == null ? clock.instant() : changed.toInstant();
			lastReset = done == null ? null : done.toInstant();
			return 1;
		}).optional();
		this.timer = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "auto-reset");
			t.setDaemon(true);
			return t;
		});
		long every = Math.max(1_000, Math.min(15_000, after.toMillis() / 4));
		timer.scheduleWithFixedDelay(this::tick, every, every, TimeUnit.MILLISECONDS);
	}

	public boolean enabled() {
		return !after.isZero() && !after.isNegative();
	}

	/** 데이터를 바꾸는 동작이 있었다. 여기서부터 시간을 다시 센다. */
	public void touched() {
		if (!enabled()) {
			return;
		}
		lastChange = clock.instant();
		boolean first = !dirty;
		dirty = true;
		if (first || Duration.between(persistedAt, lastChange).compareTo(PERSIST_EVERY) > 0) {
			persist();
		}
	}

	/** 초기화가 곧 있을 예정이라 쉬기를 미뤄야 하는지. */
	public boolean holdsRest() {
		return enabled() && dirty
				&& Duration.between(lastChange, clock.instant()).compareTo(after.plus(HOLD_REST)) < 0;
	}

	public Map<String, Object> status() {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("enabled", enabled());
		out.put("pending", enabled() && dirty);
		out.put("afterMinutes", after.toMillis() / 60_000.0);
		long left = after.minus(Duration.between(lastChange, clock.instant())).toSeconds();
		out.put("secondsLeft", enabled() && dirty ? Math.max(0, left) : null);
		out.put("waitingFor", waitingFor);
		out.put("lastResetAt", lastReset == null ? null : lastReset.toString());
		out.put("resets", resets);
		return out;
	}

	private void tick() {
		try {
			IdleRest idle = rest.getIfAvailable();
			if (!dirty || (idle != null && idle.resting())) {
				return;
			}
			String busy = busy();
			if (busy != null) {
				// 하던 일이 끝난 때부터 센다.
				lastChange = clock.instant();
				waitingFor = busy;
				return;
			}
			waitingFor = null;
			String full = full();
			if (full != null) {
				resetNow(full);
			}
			else if (Duration.between(lastChange, clock.instant()).compareTo(after) >= 0) {
				resetNow("시연이 끝나고 " + after.toMinutes() + "분이 지남");
			}
		}
		catch (Exception e) {
			log.warn("auto reset check failed: {}", e.toString());
		}
	}

	/** 지금 초기화한다. @return 했으면 true. 하던 일이 있어 못 했으면 false. */
	public synchronized boolean resetNow(String why) {
		try {
			if (live.isActive()) {
				return false;
			}
			DemoReset.Result result = reset.reset();
			live.forget();
			dirty = false;
			lastReset = clock.instant();
			resets++;
			persist();
			log.info("auto reset ({}): {}", why, result);
			return true;
		}
		catch (DemoReset.NotNow e) {
			waitingFor = e.getMessage();
			return false;
		}
		catch (Exception e) {
			log.warn("auto reset failed: {}", e.toString());
			return false;
		}
	}

	private String busy() throws Exception {
		if (live.isActive()) {
			return "운영 시나리오가 끝나기를 기다림";
		}
		if (bulk.isActive()) {
			return "대량 전송이 끝나기를 기다림";
		}
		if (queue.read().waiting() > 0) {
			return "반영하지 않은 이벤트가 끝나기를 기다림";
		}
		long money = jdbc.sql("""
				SELECT (SELECT count(*) FROM payments WHERE status = 'CONFIRMING')
				     + (SELECT count(*) FROM refunds WHERE status = 'REQUESTED')
				""").query(Long.class).single();
		return money > 0 ? "결제 확정이나 환불이 끝나기를 기다림" : null;
	}

	/** 쌓인 양이 한도를 넘었으면 그 이유. */
	private String full() throws Exception {
		if (maxEvents > 0) {
			long accepted = queue.read().accepted();
			if (accepted > maxEvents) {
				return "쌓인 이벤트 " + accepted + "건이 한도 " + maxEvents + "건을 넘음";
			}
		}
		if (maxDbMb > 0) {
			long mb = jdbc.sql("SELECT pg_database_size(current_database()) / 1048576").query(Long.class).single();
			if (mb > maxDbMb) {
				return "DB " + mb + "MB가 한도 " + maxDbMb + "MB를 넘음";
			}
		}
		return null;
	}

	private void persist() {
		persistedAt = clock.instant();
		jdbc.sql("UPDATE demo_state SET dirty = :d, last_change_at = :c, last_reset_at = :r WHERE id = 1")
			.param("d", dirty)
			.param("c", OffsetDateTime.ofInstant(lastChange, ZoneOffset.UTC))
			.param("r", lastReset == null ? null : OffsetDateTime.ofInstant(lastReset, ZoneOffset.UTC))
			.update();
	}

	@Override
	public void destroy() {
		if (timer != null) {
			timer.shutdownNow();
		}
	}
}
