package dev.usagebilling.billing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 금액 계산(Rating). 집계된 사용량에 요청 시각이 속한 단가를 붙인다 (C-26).
 * 반올림은 끝까지 계산한 뒤 마지막에 한 번만 한다 (C-11).
 */
@Service
@ConditionalOnProperty(name = "app.role.billing", havingValue = "true", matchIfMissing = true)
public class InvoiceService {

	public record Line(String model, String metricType, long priceVersionId, long quantity, BigDecimal unitPrice,
			BigDecimal amount) {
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

	/** 청구서를 만든다. 이미 있으면 고치지 않고 있는 것을 돌려준다. */
	@Transactional
	public Invoice issue(String tenantId, String periodId) {
		Optional<Invoice> existing = find(tenantId, periodId);
		if (existing.isPresent()) {
			return existing.get();
		}

		// 단가를 찾지 못한 사용량이 있으면 조용히 빼지 않고 멈춘다.
		long unpriced = jdbc.sql("""
				SELECT count(*)
				  FROM usage_sharded u
				 WHERE u.tenant_id = :tenant AND u.period_id = :period AND u.status = 'succeeded' AND u.amount > 0
				   AND NOT EXISTS (
				       SELECT 1 FROM price_versions p
				        WHERE p.model = u.model AND p.metric_type = u.metric_type
				          AND u.started_hour >= p.effective_from
				          AND (p.effective_to IS NULL OR u.started_hour < p.effective_to))
				""").param("tenant", tenantId).param("period", periodId).query(Long.class).single();
		if (unpriced > 0) {
			throw new UnpricedUsageException(
					unpriced + " usage rows of " + tenantId + " in " + periodId + " have no matching price");
		}

		// 실패한 호출(status = 'failed')은 기록에는 있지만 금액 계산에서 빠진다 (C-21, C-22).
		List<Line> lines = jdbc.sql("""
				SELECT u.model, u.metric_type, p.price_version_id, p.unit_price,
				       sum(u.amount)::bigint AS quantity,
				       sum(u.amount) * p.unit_price AS amount
				  FROM usage_sharded u
				  JOIN price_versions p
				    ON p.model = u.model AND p.metric_type = u.metric_type
				   AND u.started_hour >= p.effective_from
				   AND (p.effective_to IS NULL OR u.started_hour < p.effective_to)
				 WHERE u.tenant_id = :tenant AND u.period_id = :period AND u.status = 'succeeded'
				 GROUP BY u.model, u.metric_type, p.price_version_id, p.unit_price
				HAVING sum(u.amount) > 0
				 ORDER BY u.model, u.metric_type, p.price_version_id
				""")
			.param("tenant", tenantId)
			.param("period", periodId)
			.query((rs, n) -> new Line(rs.getString("model"), rs.getString("metric_type"),
					rs.getLong("price_version_id"), rs.getLong("quantity"), rs.getBigDecimal("unit_price"),
					rs.getBigDecimal("amount")))
			.list();

		BigDecimal exact = lines.stream().map(Line::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
		BigDecimal total = exact.setScale(0, RoundingMode.HALF_UP);

		long invoiceId = jdbc.sql("""
				INSERT INTO invoices (tenant_id, period_id, exact_amount, total_amount)
				VALUES (:tenant, :period, :exact, :total)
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
					INSERT INTO invoice_lines (invoice_id, model, metric_type, price_version_id, quantity, unit_price, amount)
					VALUES (:invoice, :model, :metric, :priceVersion, :quantity, :unitPrice, :amount)
					""")
				.param("invoice", invoiceId)
				.param("model", l.model())
				.param("metric", l.metricType())
				.param("priceVersion", l.priceVersionId())
				.param("quantity", l.quantity())
				.param("unitPrice", l.unitPrice())
				.param("amount", l.amount())
				.update();
		}
		return find(tenantId, periodId).orElseThrow();
	}

	private List<Line> lines(long invoiceId) {
		return jdbc.sql("""
				SELECT model, metric_type, price_version_id, quantity, unit_price, amount
				  FROM invoice_lines WHERE invoice_id = :invoice
				 ORDER BY model, metric_type, price_version_id
				""")
			.param("invoice", invoiceId)
			.query((rs, n) -> new Line(rs.getString("model"), rs.getString("metric_type"),
					rs.getLong("price_version_id"), rs.getLong("quantity"), rs.getBigDecimal("unit_price"),
					rs.getBigDecimal("amount")))
			.list();
	}
}
