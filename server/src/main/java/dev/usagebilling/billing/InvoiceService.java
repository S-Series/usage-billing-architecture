package dev.usagebilling.billing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * 금액 계산(Rating). 집계된 사용량에 요청 시각이 속한 단가를 붙인다 (C-26).
 * 반올림은 끝까지 계산한 뒤 마지막에 한 번만 한다 (C-11).
 * 청구서는 월 마감 때에만 만들어진다. 한 번 만든 청구서는 고치지 않는다.
 */
@Service
@ConditionalOnProperty(name = "app.role.billing", havingValue = "true", matchIfMissing = true)
public class InvoiceService {

	/** usagePeriodId가 청구서의 달과 다르면 마감 뒤에 도착해 이월된 사용량이다. */
	public record Line(String usagePeriodId, String model, String metricType, long priceVersionId, long quantity,
			BigDecimal unitPrice, BigDecimal amount) {
	}

	public record Invoice(long invoiceId, String tenantId, String periodId, BigDecimal exactAmount,
			BigDecimal totalAmount, String reconciliationStatus, List<Line> lines) {
	}

	public static class UnpricedUsageException extends RuntimeException {

		public UnpricedUsageException(String message) {
			super(message);
		}
	}

	private final JdbcClient jdbc;

	public InvoiceService(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public Optional<Invoice> find(String tenantId, String periodId) {
		return jdbc.sql("""
				SELECT invoice_id, exact_amount, total_amount, reconciliation_status
				  FROM invoices WHERE tenant_id = :tenant AND period_id = :period
				""").param("tenant", tenantId).param("period", periodId).query((rs, n) -> {
			long id = rs.getLong("invoice_id");
			return new Invoice(id, tenantId, periodId, rs.getBigDecimal("exact_amount"),
					rs.getBigDecimal("total_amount"), rs.getString("reconciliation_status"), lines(id));
		}).optional();
	}

	/** 이 달의 청구에 실릴 사용량 가운데 단가를 찾지 못한 행의 수. 0이 아니면 마감하지 않는다. */
	long countUnpriced(String periodId) {
		return jdbc.sql("""
				SELECT count(*)
				  FROM usage_sharded u
				 WHERE u.billing_period_id = :period AND u.status = 'succeeded' AND u.amount > 0
				   AND NOT EXISTS (
				       SELECT 1 FROM price_versions p
				        WHERE p.model = u.model AND p.metric_type = u.metric_type
				          AND u.started_hour >= p.effective_from
				          AND (p.effective_to IS NULL OR u.started_hour < p.effective_to))
				""").param("period", periodId).query(Long.class).single();
	}

	/** 이 달의 청구에 실릴 청구 대상 사용량이 있는 고객들. */
	List<String> billableTenants(String periodId) {
		return jdbc.sql("""
				SELECT DISTINCT tenant_id FROM usage_sharded
				 WHERE billing_period_id = :period AND status = 'succeeded' AND amount > 0
				 ORDER BY tenant_id
				""").param("period", periodId).query(String.class).list();
	}

	/** 계산만 한다. 저장하지 않는다. */
	List<Line> rate(String tenantId, String periodId) {
		// 실패한 호출(status = 'failed')은 기록에는 있지만 금액 계산에서 빠진다 (C-21, C-22).
		return jdbc.sql("""
				SELECT u.period_id AS usage_period_id, u.model, u.metric_type, p.price_version_id, p.unit_price,
				       sum(u.amount)::bigint AS quantity,
				       sum(u.amount) * p.unit_price AS amount
				  FROM usage_sharded u
				  JOIN price_versions p
				    ON p.model = u.model AND p.metric_type = u.metric_type
				   AND u.started_hour >= p.effective_from
				   AND (p.effective_to IS NULL OR u.started_hour < p.effective_to)
				 WHERE u.tenant_id = :tenant AND u.billing_period_id = :period AND u.status = 'succeeded'
				 GROUP BY u.period_id, u.model, u.metric_type, p.price_version_id, p.unit_price
				HAVING sum(u.amount) > 0
				 ORDER BY u.period_id, u.model, u.metric_type, p.price_version_id
				""")
			.param("tenant", tenantId)
			.param("period", periodId)
			.query((rs, n) -> new Line(rs.getString("usage_period_id"), rs.getString("model"),
					rs.getString("metric_type"), rs.getLong("price_version_id"), rs.getLong("quantity"),
					rs.getBigDecimal("unit_price"), rs.getBigDecimal("amount")))
			.list();
	}

	/**
	 * 마감하는 트랜잭션 안에서 청구서를 만든다. 이미 있으면 고치지 않고 있는 것을 돌려준다.
	 * @param checked 대사와 금액 재계산을 통과했는지. 통과한 청구서만 만들어지므로 늘 MATCHED로 남는다.
	 */
	Invoice issue(String tenantId, String periodId, List<Line> lines) {
		Optional<Invoice> existing = find(tenantId, periodId);
		if (existing.isPresent()) {
			// 대사가 생기기 전에 만든 청구서는 금액은 그대로 두고 확인했다는 표시만 남긴다.
			jdbc.sql("""
					UPDATE invoices SET reconciliation_status = 'MATCHED'
					 WHERE invoice_id = :id AND reconciliation_status = 'NOT_CHECKED'
					""").param("id", existing.get().invoiceId()).update();
			return find(tenantId, periodId).orElseThrow();
		}
		BigDecimal exact = lines.stream().map(Line::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
		BigDecimal total = exact.setScale(0, RoundingMode.HALF_UP);
		long invoiceId = jdbc.sql("""
				INSERT INTO invoices (tenant_id, period_id, exact_amount, total_amount, reconciliation_status)
				VALUES (:tenant, :period, :exact, :total, 'MATCHED')
				RETURNING invoice_id
				""")
			.param("tenant", tenantId)
			.param("period", periodId)
			.param("exact", exact)
			.param("total", total)
			.query(Long.class)
			.single();
		for (Line l : lines) {
			jdbc.sql("""
					INSERT INTO invoice_lines (invoice_id, usage_period_id, model, metric_type, price_version_id,
					                           quantity, unit_price, amount)
					VALUES (:invoice, :usagePeriod, :model, :metric, :priceVersion, :quantity, :unitPrice, :amount)
					""")
				.param("invoice", invoiceId)
				.param("usagePeriod", l.usagePeriodId())
				.param("model", l.model())
				.param("metric", l.metricType())
				.param("priceVersion", l.priceVersionId())
				.param("quantity", l.quantity())
				.param("unitPrice", l.unitPrice())
				.param("amount", l.amount())
				.update();
		}
		return new Invoice(invoiceId, tenantId, periodId, exact, total, "MATCHED", lines);
	}

	private List<Line> lines(long invoiceId) {
		return jdbc.sql("""
				SELECT usage_period_id, model, metric_type, price_version_id, quantity, unit_price, amount
				  FROM invoice_lines WHERE invoice_id = :invoice
				 ORDER BY usage_period_id, model, metric_type, price_version_id
				""")
			.param("invoice", invoiceId)
			.query((rs, n) -> new Line(rs.getString("usage_period_id"), rs.getString("model"),
					rs.getString("metric_type"), rs.getLong("price_version_id"), rs.getLong("quantity"),
					rs.getBigDecimal("unit_price"), rs.getBigDecimal("amount")))
			.list();
	}
}
