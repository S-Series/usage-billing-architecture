package dev.usagebilling.worker;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.Set;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import dev.usagebilling.event.UsageEvent;

/**
 * 묶음 하나를 DB에 쓴다. 책갈피, 중복 방어 기록, 합계를 트랜잭션 하나로 묶는다 (C-27).
 * 함께 반영되거나 함께 취소되므로 "합계는 저장됐는데 책갈피는 안 옮겨진" 상태가 없다.
 */
@Component
public class BatchWriter {

	private static final long GRACE_HOURS = 2;

	private final JdbcClient jdbc;
	private final NamedParameterJdbcTemplate batchJdbc;
	private final TransactionTemplate tx;

	private final Clock clock;

	public BatchWriter(JdbcClient jdbc, NamedParameterJdbcTemplate batchJdbc, TransactionTemplate tx, Clock clock) {
		this.clock = clock;
		this.jdbc = jdbc;
		this.batchJdbc = batchJdbc;
		this.tx = tx;
	}

	/** 구역의 책갈피를 읽는다. 처음 보는 구역이면 0에서 시작한다. */
	public long loadOrInitOffset(String topic, int partition) {
		jdbc.sql("""
				INSERT INTO queue_offsets (topic, partition_no, next_offset)
				VALUES (:topic, :partition, 0)
				ON CONFLICT (topic, partition_no) DO NOTHING
				""").param("topic", topic).param("partition", partition).update();
		return jdbc.sql("SELECT next_offset FROM queue_offsets WHERE topic = :topic AND partition_no = :partition")
			.param("topic", topic)
			.param("partition", partition)
			.query(Long.class)
			.single();
	}

	/** 시연용 초기화가 적어 둔 기준점. 이 위치 앞의 이벤트는 지워진 기록이라 기억을 되살릴 때 읽지 않는다. 평소에는 0. */
	public long baselineOffset(String topic, int partition) {
		return jdbc.sql("SELECT baseline_offset FROM queue_offsets WHERE topic = :topic AND partition_no = :partition")
			.param("topic", topic)
			.param("partition", partition)
			.query(Long.class)
			.optional()
			.orElse(0L);
	}

	/**
	 * @param expectedOffset 이 워커가 읽기 시작한 위치. DB의 책갈피와 같아야 저장된다.
	 * @param nextOffset 저장이 끝난 뒤의 책갈피
	 * @return 저장했으면 true. 책갈피 위치가 맞지 않아 거절됐으면 false (C-07). 이때는 아무것도 반영되지 않는다.
	 */
	public boolean write(String topic, int partition, long expectedOffset, long nextOffset, List<UsageEvent> events) {
		return write(topic, partition, expectedOffset, nextOffset, events, 0);
	}

	/**
	 * @param alreadyDropped 워커가 자기 기억으로 이미 걸러 낸 중복 건수. 책갈피 행의 중복 건수에 더한다.
	 */
	public boolean write(String topic, int partition, long expectedOffset, long nextOffset, List<UsageEvent> events,
			long alreadyDropped) {
		return Boolean.TRUE.equals(tx.execute(status -> {
			// 1. 책갈피를 조건부로 옮긴다. 이 행의 잠금이 같은 구역을 쓰려는 다른 워커를 줄 세운다.
			int moved = jdbc.sql("""
					UPDATE queue_offsets
					   SET next_offset = :next, updated_at = now()
					 WHERE topic = :topic AND partition_no = :partition
					   AND next_offset = :expected
					""")
				.param("next", nextOffset)
				.param("topic", topic)
				.param("partition", partition)
				.param("expected", expectedOffset)
				.update();
			if (moved == 0) {
				status.setRollbackOnly();
				return false;
			}
			// 2. 사용한 달이 이미 마감됐으면 그 달의 숫자는 건드리지 않고 다음 열린 달의 청구로 이월한다.
			Map<String, String> billingPeriods = new HashMap<>();
			Set<String> periods = new TreeSet<>();
			events.forEach(e -> periods.add(periodOf(e)));
			for (String periodId : periods) {
				billingPeriods.put(periodId, billingPeriodFor(periodId));
			}
			// 3. event_id를 기록한다. 이미 있던 것은 돌려받지 못하므로 새 이벤트만 가려진다.
			Set<String> fresh = events.isEmpty() ? Set.of() : insertProcessedEvents(events, billingPeriods);
			jdbc.sql("""
					UPDATE queue_offsets
					   SET applied_count = applied_count + :applied, duplicate_count = duplicate_count + :duplicates
					 WHERE topic = :topic AND partition_no = :partition
					""")
				.param("applied", fresh.size())
				.param("duplicates", alreadyDropped + events.size() - fresh.size())
				.param("topic", topic)
				.param("partition", partition)
				.update();
			if (fresh.isEmpty()) {
				return true;
			}

			// 4. 새 이벤트만 메모리에서 합친 뒤 더한다.
			Map<UsageKey, long[]> sums = new HashMap<>();
			for (UsageEvent e : events) {
				if (!fresh.contains(e.eventId())) {
					continue;
				}
				String periodId = periodOf(e);
				String billingPeriodId = billingPeriods.get(periodId);
				add(sums, e, "input_tokens", e.usage().inputTokens(), periodId, billingPeriodId);
				add(sums, e, "output_tokens", e.usage().outputTokens(), periodId, billingPeriodId);
			}
			upsertUsage(sums, partition);
			return true;
		}));
	}

	private Set<String> insertProcessedEvents(List<UsageEvent> events, Map<String, String> billingPeriods) {
		String[] billing = new String[events.size()];
		String[] ids = new String[events.size()];
		String[] tenants = new String[events.size()];
		String[] ingested = new String[events.size()];
		for (int i = 0; i < events.size(); i++) {
			UsageEvent e = events.get(i);
			ids[i] = e.eventId();
			tenants[i] = e.tenantId();
			ingested[i] = e.ingestedAt().toString();
			billing[i] = billingPeriods.get(periodOf(e));
		}
		List<String> inserted = jdbc.sql("""
				INSERT INTO processed_events (event_id, tenant_id, ingested_at, billing_period_id)
				SELECT t.event_id, t.tenant_id, t.ingested_at::timestamptz, t.billing_period_id
				  FROM unnest(CAST(:ids AS text[]), CAST(:tenants AS text[]), CAST(:ingested AS text[]),
				              CAST(:billing AS text[]))
				       AS t (event_id, tenant_id, ingested_at, billing_period_id)
				ON CONFLICT (event_id) DO NOTHING
				RETURNING event_id
				""")
			.param("ids", ids)
			.param("tenants", tenants)
			.param("ingested", ingested)
			.param("billing", billing)
			.query(String.class)
			.list();
		return new HashSet<>(inserted);
	}

	private static String periodOf(UsageEvent e) {
		return YearMonth.from(e.completedAt().atOffset(ZoneOffset.UTC)).toString();
	}

	/**
	 * 이 달에 쓴 사용량을 어느 달의 청구에 실을지 정한다. 읽는 동안 그 달의 행을 공유 잠금으로 잡아,
	 * 마감이 이 트랜잭션과 엇갈려 끼어들지 못하게 한다. 마감은 이 트랜잭션이 끝난 뒤에 진행되거나,
	 * 먼저 끝났다면 여기서 마감된 것으로 보인다.
	 */
	private String billingPeriodFor(String periodId) {
		ensurePeriod(periodId);
		if (statusForShare(periodId).equals("OPEN")) {
			return periodId;
		}
		Optional<String> nextOpen = jdbc.sql("""
				SELECT period_id FROM billing_periods
				 WHERE status = 'OPEN' AND period_id > :id
				 ORDER BY period_id LIMIT 1
				   FOR SHARE
				""").param("id", periodId).query(String.class).optional();
		if (nextOpen.isPresent()) {
			return nextOpen.get();
		}
		// 뒤의 달이 모두 마감됐거나 아직 없으면 지금 달에 싣는다.
		YearMonth now = YearMonth.from(clock.instant().atOffset(ZoneOffset.UTC));
		YearMonth after = YearMonth.parse(periodId).plusMonths(1);
		YearMonth target = now.isAfter(after) ? now : after;
		while (true) {
			ensurePeriod(target.toString());
			if (statusForShare(target.toString()).equals("OPEN")) {
				return target.toString();
			}
			target = target.plusMonths(1);
		}
	}

	private String statusForShare(String periodId) {
		return jdbc.sql("SELECT status FROM billing_periods WHERE period_id = :id FOR SHARE")
			.param("id", periodId)
			.query(String.class)
			.single();
	}

	private static void add(Map<UsageKey, long[]> sums, UsageEvent e, String metricType, long amount,
			String periodId, String billingPeriodId) {
		UsageKey key = new UsageKey(e.tenantId(), e.model(), metricType, e.status().dbValue(),
				e.startedAt().truncatedTo(ChronoUnit.HOURS), periodId, billingPeriodId,
				e.ingestedAt().atOffset(ZoneOffset.UTC).toLocalDate());
		long[] sum = sums.computeIfAbsent(key, k -> new long[2]);
		sum[0] = Math.addExact(sum[0], amount);
		sum[1] += 1;
	}

	private void ensurePeriod(String periodId) {
		YearMonth month = YearMonth.parse(periodId);
		Instant start = month.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
		Instant end = month.plusMonths(1).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
		jdbc.sql("""
				INSERT INTO billing_periods (period_id, start_at, end_at, grace_until)
				VALUES (:id, :start, :end, :grace)
				ON CONFLICT (period_id) DO NOTHING
				""")
			.param("id", periodId)
			.param("start", Timestamp.from(start))
			.param("end", Timestamp.from(end))
			.param("grace", Timestamp.from(end.plus(GRACE_HOURS, ChronoUnit.HOURS)))
			.update();
	}

	private void upsertUsage(Map<UsageKey, long[]> sums, int shardId) {
		if (sums.isEmpty()) {
			return;
		}
		MapSqlParameterSource[] rows = sums.entrySet().stream().map(en -> {
			UsageKey k = en.getKey();
			return new MapSqlParameterSource().addValue("tenant", k.tenantId())
				.addValue("model", k.model())
				.addValue("metric", k.metricType())
				.addValue("status", k.status())
				.addValue("startedHour", Timestamp.from(k.startedHour()))
				.addValue("period", k.periodId())
				.addValue("billingPeriod", k.billingPeriodId())
				.addValue("ingestedDate", java.sql.Date.valueOf(k.ingestedDate()))
				.addValue("shard", shardId)
				.addValue("amount", en.getValue()[0])
				.addValue("count", en.getValue()[1]);
		}).toArray(MapSqlParameterSource[]::new);
		batchJdbc.batchUpdate("""
				INSERT INTO usage_sharded (tenant_id, model, metric_type, status, started_hour, period_id,
				                           billing_period_id, ingested_date, shard_id, amount, event_count)
				VALUES (:tenant, :model, :metric, :status, :startedHour, :period, :billingPeriod, :ingestedDate,
				        :shard, :amount, :count)
				ON CONFLICT (tenant_id, model, metric_type, status, started_hour, period_id, billing_period_id,
				             ingested_date, shard_id)
				DO UPDATE SET amount = usage_sharded.amount + EXCLUDED.amount,
				              event_count = usage_sharded.event_count + EXCLUDED.event_count
				""", rows);
	}
}
