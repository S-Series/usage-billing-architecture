package dev.usagebilling.reconcile;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import dev.usagebilling.archive.RawArchive;
import dev.usagebilling.overview.QueueStats;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 대사. 도착 날짜 하나를 두 경로로 따로 더해 비교한다 (C-10).
 * 한쪽은 원본 보관소의 이벤트를 event_id로 한 번씩만 세어 그냥 더한 값이고, 다른 쪽은 워커가 만든 집계다.
 * 워커의 코드를 쓰지 않고 여기서 따로 읽고 더한다. 같은 코드로 만든 두 값은 같은 곳에서 같이 틀리기 때문이다.
 */
@Service
public class ReconciliationService {

	private static final int MAX_STORED_DIFFS = 200;

	public record Key(String tenantId, String model, String metricType, String status, Instant startedHour,
			String periodId) implements Comparable<Key> {

		@Override
		public int compareTo(Key o) {
			int c = tenantId.compareTo(o.tenantId);
			c = c != 0 ? c : startedHour.compareTo(o.startedHour);
			c = c != 0 ? c : model.compareTo(o.model);
			c = c != 0 ? c : metricType.compareTo(o.metricType);
			c = c != 0 ? c : status.compareTo(o.status);
			return c != 0 ? c : periodId.compareTo(o.periodId);
		}
	}

	public record Diff(String tenantId, String model, String metricType, String status, Instant startedHour,
			String periodId, long archiveAmount, long dbAmount, long archiveEvents, long dbEvents) {
	}

	/** status는 MATCHED, MISMATCHED, 또는 아직 비교할 수 없으면 NOT_READY. */
	public record Result(Long runId, LocalDate ingestedDate, String status, long archiveEvents, long dbEvents,
			BigDecimal archiveTokens, BigDecimal dbTokens, int diffCount, List<Diff> diffs, String reason,
			Instant checkedAt) {
	}

	private final RawArchive archive;

	private final QueueStats queueStats;

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final ObjectMapper json;

	public ReconciliationService(RawArchive archive, QueueStats queueStats, JdbcClient jdbc, TransactionTemplate tx,
			ObjectMapper json) {
		this.archive = archive;
		this.queueStats = queueStats;
		this.jdbc = jdbc;
		this.tx = tx;
		this.json = json;
	}

	/** 큐에 들어온 것을 워커와 보관소가 둘 다 끝까지 읽었을 때만 비교가 뜻이 있다. 아니면 이유를 돌려준다. */
	public String notReadyReason() {
		try {
			QueueStats.Queue queue = queueStats.read();
			if (queue.waiting() > 0) {
				return "큐에서 기다리는 " + queue.waiting() + "건을 워커가 아직 반영하지 않았습니다";
			}
			long behind = 0;
			for (QueueStats.Partition p : queue.partitions()) {
				behind += Math.max(0, p.endOffset() - archive.nextOffset(p.partition()));
			}
			return behind > 0 ? "원본 보관소가 " + behind + "건을 아직 보관하지 않았습니다" : null;
		}
		catch (Exception e) {
			return "큐의 상태를 읽지 못했습니다: " + e.getMessage();
		}
	}

	/** 대사할 날짜들. 원본이나 집계 가운데 한쪽에라도 있는 도착 날짜. */
	public List<LocalDate> dates() {
		Set<LocalDate> dates = new TreeSet<>(archive.dates());
		dates.addAll(jdbc.sql("SELECT DISTINCT ingested_date FROM usage_sharded")
			.query((rs, n) -> rs.getDate(1).toLocalDate())
			.list());
		return List.copyOf(dates);
	}

	public Result run(LocalDate date) {
		String reason = notReadyReason();
		if (reason != null) {
			return new Result(null, date, "NOT_READY", 0, 0, BigDecimal.ZERO, BigDecimal.ZERO, 0, List.of(), reason,
					Instant.now());
		}
		Map<Key, long[]> fromArchive = sumArchive(date);
		Map<Key, long[]> fromDb = sumDb(date);

		Set<Key> keys = new TreeSet<>(fromArchive.keySet());
		keys.addAll(fromDb.keySet());
		long[] none = new long[2];
		List<Diff> diffs = new ArrayList<>();
		for (Key k : keys) {
			long[] a = fromArchive.getOrDefault(k, none);
			long[] d = fromDb.getOrDefault(k, none);
			if (a[0] != d[0] || a[1] != d[1]) {
				diffs.add(new Diff(k.tenantId(), k.model(), k.metricType(), k.status(), k.startedHour(), k.periodId(),
						a[0], d[0], a[1], d[1]));
			}
		}
		String status = diffs.isEmpty() ? "MATCHED" : "MISMATCHED";
		long archiveEvents = events(fromArchive);
		long dbEvents = events(fromDb);
		BigDecimal archiveTokens = tokens(fromArchive);
		BigDecimal dbTokens = tokens(fromDb);
		List<Diff> stored = diffs.size() > MAX_STORED_DIFFS ? diffs.subList(0, MAX_STORED_DIFFS) : diffs;

		Long runId = tx.execute(s -> {
			long id = jdbc.sql("""
					INSERT INTO reconciliation_runs (ingested_date, status, archive_events, db_events,
					                                 archive_tokens, db_tokens, diff_count)
					VALUES (:date, :status, :archiveEvents, :dbEvents, :archiveTokens, :dbTokens, :diffs)
					RETURNING run_id
					""")
				.param("date", java.sql.Date.valueOf(date))
				.param("status", status)
				.param("archiveEvents", archiveEvents)
				.param("dbEvents", dbEvents)
				.param("archiveTokens", archiveTokens)
				.param("dbTokens", dbTokens)
				.param("diffs", diffs.size())
				.query(Long.class)
				.single();
			for (Diff d : stored) {
				jdbc.sql("""
						INSERT INTO reconciliation_diffs (run_id, tenant_id, model, metric_type, status, started_hour,
						                                  period_id, archive_amount, db_amount, archive_events, db_events)
						VALUES (:run, :tenant, :model, :metric, :status, :hour, :period, :aa, :da, :ae, :de)
						""")
					.param("run", id)
					.param("tenant", d.tenantId())
					.param("model", d.model())
					.param("metric", d.metricType())
					.param("status", d.status())
					.param("hour", Timestamp.from(d.startedHour()))
					.param("period", d.periodId())
					.param("aa", d.archiveAmount())
					.param("da", d.dbAmount())
					.param("ae", d.archiveEvents())
					.param("de", d.dbEvents())
					.update();
			}
			return id;
		});
		return new Result(runId, date, status, archiveEvents, dbEvents, archiveTokens, dbTokens, diffs.size(), stored,
				null, Instant.now());
	}

	/** 날짜마다 가장 최근의 대사 결과. 최근 날짜부터. */
	public List<Result> latest(int limit) {
		return jdbc.sql("""
				SELECT DISTINCT ON (ingested_date) run_id, ingested_date, status, archive_events, db_events,
				       archive_tokens, db_tokens, diff_count, checked_at
				  FROM reconciliation_runs
				 ORDER BY ingested_date DESC, run_id DESC
				 LIMIT :limit
				""").param("limit", limit).query((rs, n) -> {
			long runId = rs.getLong("run_id");
			return new Result(runId, rs.getDate("ingested_date").toLocalDate(), rs.getString("status"),
					rs.getLong("archive_events"), rs.getLong("db_events"), rs.getBigDecimal("archive_tokens"),
					rs.getBigDecimal("db_tokens"), rs.getInt("diff_count"), diffs(runId), null,
					rs.getTimestamp("checked_at").toInstant());
		}).list();
	}

	private List<Diff> diffs(long runId) {
		return jdbc.sql("""
				SELECT tenant_id, model, metric_type, status, started_hour, period_id,
				       archive_amount, db_amount, archive_events, db_events
				  FROM reconciliation_diffs WHERE run_id = :run
				 ORDER BY tenant_id, started_hour, model, metric_type LIMIT 20
				""")
			.param("run", runId)
			.query((rs, n) -> new Diff(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
					rs.getTimestamp(5).toInstant(), rs.getString(6), rs.getLong(7), rs.getLong(8), rs.getLong(9),
					rs.getLong(10)))
			.list();
	}

	/**
	 * 원본에서 그 날짜에 처음 도착한 이벤트만 더한다.
	 * 같은 event_id가 앞선 날짜나 같은 날짜에 이미 있었으면 재전송이므로 세지 않는다.
	 */
	private Map<Key, long[]> sumArchive(LocalDate date) {
		Set<String> seen = new HashSet<>();
		for (LocalDate earlier : archive.dates()) {
			if (earlier.isBefore(date)) {
				archive.forEachLine(earlier, line -> seen.add(json.readTree(line).get("event_id").asString()));
			}
		}
		Map<Key, long[]> sums = new HashMap<>();
		archive.forEachLine(date, line -> {
			JsonNode e = json.readTree(line);
			if (!seen.add(e.get("event_id").asString())) {
				return;
			}
			Instant startedHour = Instant.parse(e.get("started_at").asString()).truncatedTo(ChronoUnit.HOURS);
			String period = YearMonth.from(Instant.parse(e.get("completed_at").asString()).atOffset(ZoneOffset.UTC))
				.toString();
			for (String metric : List.of("input_tokens", "output_tokens")) {
				Key key = new Key(e.get("tenant_id").asString(), e.get("model").asString(), metric,
						e.get("status").asString(), startedHour, period);
				long[] sum = sums.computeIfAbsent(key, k -> new long[2]);
				sum[0] += e.get("usage").get(metric).asLong();
				sum[1] += 1;
			}
		});
		return sums;
	}

	private Map<Key, long[]> sumDb(LocalDate date) {
		Map<Key, long[]> sums = new HashMap<>();
		jdbc.sql("""
				SELECT tenant_id, model, metric_type, status, started_hour, period_id,
				       sum(amount)::bigint AS amount, sum(event_count)::bigint AS events
				  FROM usage_sharded
				 WHERE ingested_date = :date
				 GROUP BY tenant_id, model, metric_type, status, started_hour, period_id
				""").param("date", java.sql.Date.valueOf(date)).query(rs -> {
			sums.put(new Key(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
					rs.getTimestamp(5).toInstant(), rs.getString(6)), new long[] { rs.getLong(7), rs.getLong(8) });
		});
		return sums;
	}

	private static long events(Map<Key, long[]> sums) {
		return sums.entrySet()
			.stream()
			.filter(e -> e.getKey().metricType().equals("input_tokens"))
			.mapToLong(e -> e.getValue()[1])
			.sum();
	}

	private static BigDecimal tokens(Map<Key, long[]> sums) {
		return sums.values().stream().map(v -> BigDecimal.valueOf(v[0])).reduce(BigDecimal.ZERO, BigDecimal::add);
	}
}
