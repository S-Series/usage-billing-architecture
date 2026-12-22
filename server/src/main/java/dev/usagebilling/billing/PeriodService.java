package dev.usagebilling.billing;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import dev.usagebilling.reconcile.ReconciliationService;

/**
 * 월 마감. 조건을 모두 통과했을 때만 그 달을 닫고 청구서를 만든다.
 * 하나라도 걸리면 아무것도 바꾸지 않고 이유를 돌려준다.
 */
@Service
@ConditionalOnProperty(name = "app.role.billing", havingValue = "true", matchIfMissing = true)
public class PeriodService {

	public record Period(String periodId, String status, Instant graceUntil, Instant closedAt, long tenants,
			long invoices, BigDecimal invoicedTotal, long carriedInTokens) {
	}

	/** closed가 false면 reasons에 막힌 이유가 들어 있다. */
	public record CloseResult(String periodId, boolean closed, List<String> reasons, int invoices,
			BigDecimal invoicedTotal) {
	}

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final Clock clock;

	private final ReconciliationService reconciliation;

	private final AmountRecalculator recalculator;

	private final InvoiceService invoices;

	public PeriodService(JdbcClient jdbc, TransactionTemplate tx, Clock clock, ReconciliationService reconciliation,
			AmountRecalculator recalculator, InvoiceService invoices) {
		this.jdbc = jdbc;
		this.tx = tx;
		this.clock = clock;
		this.reconciliation = reconciliation;
		this.recalculator = recalculator;
		this.invoices = invoices;
	}

	public List<Period> list() {
		return jdbc.sql("""
				SELECT p.period_id, p.status, p.grace_until, p.closed_at,
				       (SELECT count(DISTINCT u.tenant_id) FROM usage_sharded u WHERE u.billing_period_id = p.period_id),
				       (SELECT count(*) FROM invoices i WHERE i.period_id = p.period_id),
				       (SELECT coalesce(sum(i.total_amount), 0) FROM invoices i WHERE i.period_id = p.period_id),
				       (SELECT coalesce(sum(u.amount), 0)::bigint FROM usage_sharded u
				         WHERE u.billing_period_id = p.period_id AND u.period_id <> p.period_id)
				  FROM billing_periods p ORDER BY p.period_id
				""")
			.query((rs, n) -> new Period(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant(),
					rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant(), rs.getLong(5), rs.getLong(6),
					rs.getBigDecimal(7), rs.getLong(8)))
			.list();
	}

	public CloseResult close(String periodId) {
		return tx.execute(status -> {
			// 이 잠금이 걸린 동안에는 워커가 이 달의 사용량을 더하지 못한다.
			var period = jdbc.sql("""
					SELECT status, start_at, grace_until FROM billing_periods WHERE period_id = :id FOR UPDATE
					""")
				.param("id", periodId)
				.query((rs, n) -> new Object[] { rs.getString(1), rs.getTimestamp(2).toInstant(),
						rs.getTimestamp(3).toInstant() })
				.optional();
			if (period.isEmpty()) {
				return new CloseResult(periodId, false, List.of("그런 청구 구간이 없습니다"), 0, BigDecimal.ZERO);
			}
			if (period.get()[0].equals("CLOSED")) {
				return new CloseResult(periodId, false, List.of("이미 마감된 구간입니다"), 0, BigDecimal.ZERO);
			}
			List<String> reasons = new ArrayList<>();
			Instant graceUntil = (Instant) period.get()[2];
			if (clock.instant().isBefore(graceUntil)) {
				reasons.add("늦은 이벤트를 받는 유예 시간이 아직 끝나지 않았습니다 (" + graceUntil + "까지)");
			}
			String notReady = reconciliation.notReadyReason();
			if (notReady != null) {
				reasons.add(notReady);
			}
			long unpriced = invoices.countUnpriced(periodId);
			if (unpriced > 0) {
				reasons.add("단가를 찾지 못한 사용량이 " + unpriced + "행 있습니다");
			}
			if (!reasons.isEmpty()) {
				return new CloseResult(periodId, false, reasons, 0, BigDecimal.ZERO);
			}

			// 1. 사용량 대사. 이 달이 시작된 뒤에 도착한 모든 날짜를 다시 비교한다.
			LocalDate from = ((Instant) period.get()[1]).atOffset(ZoneOffset.UTC).toLocalDate();
			for (LocalDate date : reconciliation.dates()) {
				if (date.isBefore(from)) {
					continue;
				}
				ReconciliationService.Result r = reconciliation.run(date);
				if (!r.status().equals("MATCHED")) {
					reasons.add(date + " 도착분의 원본과 집계가 " + r.diffCount() + "곳에서 다릅니다");
				}
			}
			if (!reasons.isEmpty()) {
				return new CloseResult(periodId, false, reasons, 0, BigDecimal.ZERO);
			}

			// 2. 금액 대사. 이 달에 쓴 사용량의 금액을 원본과 단가표만으로 다시 계산해 청구 경로의 값과 비교한다.
			Map<String, BigDecimal> recalculated = recalculator.exactAmountsByTenant(periodId);
			Map<String, List<InvoiceService.Line>> rated = new HashMap<>();
			for (String tenant : invoices.billableTenants(periodId)) {
				List<InvoiceService.Line> lines = invoices.rate(tenant, periodId);
				rated.put(tenant, lines);
				BigDecimal own = lines.stream()
					.filter(l -> l.usagePeriodId().equals(periodId))
					.map(InvoiceService.Line::amount)
					.reduce(BigDecimal.ZERO, BigDecimal::add);
				BigDecimal expected = recalculated.getOrDefault(tenant, BigDecimal.ZERO);
				if (own.compareTo(expected) != 0 && reasons.size() < 5) {
					reasons.add(tenant + "의 금액이 다릅니다. 청구 경로 " + own.stripTrailingZeros().toPlainString()
							+ ", 원본 재계산 " + expected.stripTrailingZeros().toPlainString());
				}
				// 마감 전에 이미 만들어진 청구서가 있다면 지금 계산한 금액과 같아야 한다. 청구서는 고치지 않기 때문이다.
				BigDecimal all = lines.stream().map(InvoiceService.Line::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
				var existing = invoices.find(tenant, periodId);
				if (existing.isPresent() && existing.get().exactAmount().compareTo(all) != 0 && reasons.size() < 5) {
					reasons.add(tenant + "에게 이미 발행된 청구서(" + existing.get().exactAmount().stripTrailingZeros().toPlainString()
							+ ")가 지금 계산한 금액(" + all.stripTrailingZeros().toPlainString() + ")과 다릅니다");
				}
			}
			if (!reasons.isEmpty()) {
				return new CloseResult(periodId, false, reasons, 0, BigDecimal.ZERO);
			}

			// 3. 닫고 청구서를 만든다. 여기서부터 이 달의 집계와 청구서는 고치지 않는다.
			jdbc.sql("UPDATE billing_periods SET status = 'CLOSED', closed_at = :now WHERE period_id = :id")
				.param("now", Timestamp.from(clock.instant()))
				.param("id", periodId)
				.update();
			BigDecimal total = BigDecimal.ZERO;
			for (var entry : rated.entrySet()) {
				total = total.add(invoices.issue(entry.getKey(), periodId, entry.getValue()).totalAmount());
			}
			return new CloseResult(periodId, true, List.of(), rated.size(), total);
		});
	}
}
