package dev.usagebilling.portal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import dev.usagebilling.billing.InvoiceService;
import dev.usagebilling.payment.SettlementService;

/**
 * 고객 화면이 읽는 조회. 고객 한 명의 것만 돌려준다.
 * 모든 조회가 tenant_id 조건으로 시작하므로 다른 고객의 행은 서버에서부터 섞이지 않는다.
 * 아직 로그인이 없다. 주소의 tenant_id를 그대로 믿으므로 지금은 시연용이다.
 */
@RestController
@ConditionalOnProperty(name = "app.role.billing", havingValue = "true", matchIfMissing = true)
public class PortalController {

	/** 아직 마감하지 않은 달의 사용량 한 줄. estimated는 지금 단가로 계산한 값이고 확정 금액이 아니다. */
	public record UsageLine(String model, String metricType, long quantity, BigDecimal unitPrice, BigDecimal estimated) {
	}

	/**
	 * @param estimatedExact 반올림하기 전의 합
	 * @param estimatedTotal 원 단위로 반올림한 예상 요금. 마감 때 대사와 번복을 거쳐 확정된다
	 * @param failedTokens 실패한 호출의 토큰. 기록하되 청구하지 않는다
	 * @param carriedInTokens 앞선 달에 썼지만 마감 뒤에 도착해 이 달 청구로 넘어온 토큰
	 */
	public record OpenMonth(String periodId, List<UsageLine> lines, List<Day> days, BigDecimal estimatedExact,
			BigDecimal estimatedTotal, long failedTokens, long carriedInTokens, long unpricedTokens) {
	}

	/** 하루 동안 쓴 양. date는 호출을 시작한 날(UTC)이다. */
	public record Day(String date, long inputTokens, long outputTokens, BigDecimal estimated) {
	}

	/**
	 * 청구서를 날짜별로 나눠 본 한 줄. 발행한 청구서의 기록은 그대로 두고, 같은 사용량 집계를 더 잘게 읽은 것이다.
	 * amount는 반올림하지 않은 값이라, 한 청구서의 줄을 모두 더하면 청구서의 반올림 전 금액과 같다.
	 * usagePeriodId가 청구서의 달과 다르면 앞선 달에 쓰고 마감 뒤에 도착해 넘어온 사용량이다.
	 */
	public record Detail(String date, String usagePeriodId, String model, String metricType, long quantity,
			BigDecimal unitPrice, BigDecimal amount) {
	}

	public record InvoiceView(InvoiceService.Invoice invoice, SettlementService.Settlement settlement,
			List<Detail> details) {
	}

	public record Portal(String tenantId, String name, List<OpenMonth> openMonths, List<InvoiceView> invoices,
			SettlementService.Account account) {
	}

	private final JdbcClient jdbc;
	private final InvoiceService invoices;
	private final SettlementService settlements;
	private final boolean demoEnabled;

	public PortalController(JdbcClient jdbc, InvoiceService invoices, SettlementService settlements,
			@Value("${app.demo.enabled:false}") boolean demoEnabled) {
		this.jdbc = jdbc;
		this.invoices = invoices;
		this.settlements = settlements;
		this.demoEnabled = demoEnabled;
	}

	/** 시연용 고객 고르기. 로그인을 대신하는 것이라 시연 조작이 켜져 있을 때만 목록을 준다. */
	@GetMapping("/v1/portal/tenants")
	public ResponseEntity<Object> tenants() {
		if (!demoEnabled) {
			return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "시연 조작이 꺼져 있습니다"));
		}
		return ResponseEntity.ok(jdbc.sql("""
				SELECT t.tenant_id, t.name,
				       (SELECT count(*) FROM invoices i WHERE i.tenant_id = t.tenant_id) AS invoices
				  FROM tenants t ORDER BY t.tenant_id
				""")
			.query((rs, n) -> Map.<String, Object>of("tenantId", rs.getString(1), "name", rs.getString(2), "invoices",
					rs.getLong(3)))
			.list());
	}

	@GetMapping("/v1/portal/{tenantId}")
	public ResponseEntity<Object> portal(@PathVariable String tenantId) {
		String name = jdbc.sql("SELECT name FROM tenants WHERE tenant_id = :t")
			.param("t", tenantId)
			.query(String.class)
			.optional()
			.orElse(null);
		if (name == null) {
			return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "없는 고객입니다"));
		}
		List<String> periodIds = jdbc.sql("""
				SELECT i.period_id FROM invoices i WHERE i.tenant_id = :t ORDER BY i.period_id DESC
				""").param("t", tenantId).query(String.class).list();
		List<InvoiceView> views = new ArrayList<>();
		for (String periodId : periodIds) {
			invoices.find(tenantId, periodId)
				.ifPresent(inv -> views.add(new InvoiceView(inv, settlements.settlement(inv.invoiceId()),
						details(tenantId, periodId))));
		}
		SettlementService.Account account = settlements.account(tenantId);
		return ResponseEntity.ok(new Portal(tenantId, name, openMonths(tenantId), views, account));
	}

	private List<Detail> details(String tenantId, String periodId) {
		return jdbc.sql("""
				SELECT to_char(u.started_hour AT TIME ZONE 'UTC', 'YYYY-MM-DD') AS day, u.period_id,
				       u.model, u.metric_type, p.unit_price,
				       sum(u.amount) AS quantity, sum(u.amount) * p.unit_price AS amount
				  FROM usage_sharded u
				  JOIN price_versions p
				    ON p.model = u.model AND p.metric_type = u.metric_type
				   AND u.started_hour >= p.effective_from
				   AND (p.effective_to IS NULL OR u.started_hour < p.effective_to)
				 WHERE u.tenant_id = :t AND u.billing_period_id = :p AND u.status = 'succeeded' AND u.amount > 0
				 GROUP BY 1, u.period_id, u.model, u.metric_type, p.price_version_id, p.unit_price
				 ORDER BY 1, u.model, u.metric_type
				""")
			.param("t", tenantId)
			.param("p", periodId)
			.query((rs, n) -> new Detail(rs.getString("day"), rs.getString("period_id"), rs.getString("model"),
					rs.getString("metric_type"), rs.getLong("quantity"), rs.getBigDecimal("unit_price"),
					rs.getBigDecimal("amount")))
			.list();
	}

	/** 아직 마감하지 않은 달에 청구될 이 고객의 사용량. 청구서와 같은 방법으로 단가를 찾는다 (시작 시각의 단가). */
	private List<OpenMonth> openMonths(String tenantId) {
		record Row(String period, String model, String metric, long quantity, BigDecimal unitPrice, BigDecimal amount) {
		}
		List<Row> rows = jdbc.sql("""
				SELECT u.billing_period_id, u.model, u.metric_type, p.unit_price,
				       sum(u.amount) AS quantity, sum(u.amount) * p.unit_price AS amount
				  FROM usage_sharded u
				  LEFT JOIN price_versions p
				    ON p.model = u.model AND p.metric_type = u.metric_type
				   AND u.started_hour >= p.effective_from
				   AND (p.effective_to IS NULL OR u.started_hour < p.effective_to)
				 WHERE u.tenant_id = :t AND u.status = 'succeeded' AND u.amount > 0
				   AND NOT EXISTS (SELECT 1 FROM billing_periods b
				                    WHERE b.period_id = u.billing_period_id AND b.status = 'CLOSED')
				 GROUP BY u.billing_period_id, u.model, u.metric_type, p.unit_price
				 ORDER BY u.billing_period_id DESC, u.model, u.metric_type
				""")
			.param("t", tenantId)
			.query((rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong("quantity"),
					rs.getBigDecimal("unit_price"), rs.getBigDecimal("amount")))
			.list();
		List<OpenMonth> months = new ArrayList<>();
		for (String period : rows.stream().map(Row::period).distinct().toList()) {
			List<UsageLine> lines = new ArrayList<>();
			BigDecimal exact = BigDecimal.ZERO;
			long unpriced = 0;
			for (Row r : rows) {
				if (!r.period().equals(period)) {
					continue;
				}
				if (r.unitPrice() == null) {
					unpriced += r.quantity();
					continue;
				}
				lines.add(new UsageLine(r.model(), r.metric(), r.quantity(), r.unitPrice(), r.amount()));
				exact = exact.add(r.amount());
			}
			long failed = jdbc.sql("""
					SELECT coalesce(sum(amount), 0) FROM usage_sharded
					 WHERE tenant_id = :t AND billing_period_id = :p AND status = 'failed'
					""").param("t", tenantId).param("p", period).query(Long.class).single();
			long carried = jdbc.sql("""
					SELECT coalesce(sum(amount), 0) FROM usage_sharded
					 WHERE tenant_id = :t AND billing_period_id = :p AND period_id <> :p AND status = 'succeeded'
					""").param("t", tenantId).param("p", period).query(Long.class).single();
			List<Day> days = jdbc.sql("""
					SELECT to_char(u.started_hour AT TIME ZONE 'UTC', 'YYYY-MM-DD') AS day,
					       coalesce(sum(u.amount) FILTER (WHERE u.metric_type = 'input_tokens'), 0) AS input,
					       coalesce(sum(u.amount) FILTER (WHERE u.metric_type = 'output_tokens'), 0) AS output,
					       coalesce(sum(u.amount * p.unit_price), 0) AS amount
					  FROM usage_sharded u
					  LEFT JOIN price_versions p
					    ON p.model = u.model AND p.metric_type = u.metric_type
					   AND u.started_hour >= p.effective_from
					   AND (p.effective_to IS NULL OR u.started_hour < p.effective_to)
					 WHERE u.tenant_id = :t AND u.billing_period_id = :p AND u.status = 'succeeded' AND u.amount > 0
					 GROUP BY 1 ORDER BY 1
					""")
				.param("t", tenantId)
				.param("p", period)
				.query((rs, n) -> new Day(rs.getString("day"), rs.getLong("input"), rs.getLong("output"),
						rs.getBigDecimal("amount")))
				.list();
			months.add(new OpenMonth(period, lines, days, exact, exact.setScale(0, RoundingMode.HALF_UP), failed, carried,
					unpriced));
		}
		return months;
	}
}
