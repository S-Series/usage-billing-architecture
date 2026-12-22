package dev.usagebilling.billing;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import dev.usagebilling.archive.RawArchive;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 금액을 원본과 단가표만으로 다시 계산한다 (C-30). 청구 경로의 집계와 SQL을 쓰지 않는다.
 * 이벤트를 하나씩 읽어 그 요청 시각의 단가를 곱해 더하는, 일부러 단순하게 둔 코드다.
 */
@Component
public class AmountRecalculator {

	private record Price(String model, String metricType, Instant from, Instant to, BigDecimal unitPrice) {
	}

	private final RawArchive archive;

	private final JdbcClient jdbc;

	private final ObjectMapper json;

	public AmountRecalculator(RawArchive archive, JdbcClient jdbc, ObjectMapper json) {
		this.archive = archive;
		this.jdbc = jdbc;
		this.json = json;
	}

	/** 그 달에 완료된 성공 호출의 금액을 고객별로 돌려준다. 반올림하지 않은 값이다. */
	public Map<String, BigDecimal> exactAmountsByTenant(String periodId) {
		List<Price> prices = jdbc.sql("""
				SELECT model, metric_type, effective_from, effective_to, unit_price FROM price_versions
				""")
			.query((rs, n) -> new Price(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant(),
					rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant(), rs.getBigDecimal(5)))
			.list();
		Map<String, List<Price>> byKey = new HashMap<>();
		for (Price p : prices) {
			byKey.computeIfAbsent(p.model() + "|" + p.metricType(), k -> new ArrayList<>()).add(p);
		}
		Set<String> seen = new HashSet<>();
		Map<String, BigDecimal> totals = new HashMap<>();
		for (var date : archive.dates()) {
			archive.forEachLine(date, line -> {
				JsonNode e = json.readTree(line);
				if (!seen.add(e.get("event_id").asString())) {
					return;
				}
				Instant completed = Instant.parse(e.get("completed_at").asString());
				if (!YearMonth.from(completed.atOffset(ZoneOffset.UTC)).toString().equals(periodId)
						|| !e.get("status").asString().equals("succeeded")) {
					return;
				}
				Instant started = Instant.parse(e.get("started_at").asString());
				BigDecimal amount = BigDecimal.ZERO;
				for (String metric : List.of("input_tokens", "output_tokens")) {
					long tokens = e.get("usage").get(metric).asLong();
					if (tokens == 0) {
						continue;
					}
					BigDecimal unitPrice = byKey.getOrDefault(e.get("model").asString() + "|" + metric, List.of())
						.stream()
						.filter(p -> !started.isBefore(p.from()) && (p.to() == null || started.isBefore(p.to())))
						.map(Price::unitPrice)
						.findFirst()
						.orElseThrow(() -> new IllegalStateException(
								"no price for " + e.get("model").asString() + " " + metric + " at " + started));
					amount = amount.add(unitPrice.multiply(BigDecimal.valueOf(tokens)));
				}
				totals.merge(e.get("tenant_id").asString(), amount, BigDecimal::add);
			});
		}
		return totals;
	}
}
