package dev.usagebilling;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import dev.usagebilling.billing.InvoiceService;

/**
 * 첫 구현 목표: 정답표 일곱 줄을 넣으면 손으로 계산한 금액과 똑같은 청구서가 나온다
 * (docs/05-scenario-data.md 7장). 수집 서버, 큐, 워커, DB, 청구를 실제로 한 번 관통한다.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		// 다른 시험이 DB에 직접 넣은 사용량이 대사에 섞이지 않도록 따로 띄운다.
		properties = "spring.application.name=answer-table-test")
class AnswerTableTest {

	@Value("${local.server.port}")
	int port;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	javax.sql.DataSource dataSource;

	@Autowired
	InvoiceService invoices;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void sevenEventsProduceTheHandCalculatedInvoice() throws Exception {
		new ResourceDatabasePopulator(new ClassPathResource("demo/answer-table/seed.sql")).execute(dataSource);

		List<String> events = new ClassPathResource("demo/answer-table/events.jsonl")
			.getContentAsString(StandardCharsets.UTF_8)
			.lines()
			.filter(l -> !l.isBlank())
			.toList();
		assertThat(events).hasSize(7);
		for (String event : events) {
			HttpResponse<String> ack = post("/v1/events", event);
			assertThat(ack.statusCode()).as(ack.body()).isEqualTo(202);
		}

		// 큐에 들어간 일곱 건을 워커가 모두 지나갈 때까지 기다린다.
		waitUntil(() -> jdbc.sql("SELECT coalesce(sum(next_offset), 0) FROM queue_offsets")
			.query(Long.class)
			.single() == 7);

		// 3번은 2번의 재전송이라 한 번만 반영된다.
		assertThat(jdbc.sql("SELECT count(*) FROM processed_events").query(Long.class).single()).isEqualTo(6);
		// 5번은 실패한 호출이다. 기록에는 남는다.
		assertThat(jdbc.sql("""
				SELECT sum(amount) FROM usage_sharded
				 WHERE status = 'failed' AND metric_type = 'input_tokens'
				""").query(Long.class).single()).isEqualTo(1360);

		// 청구서는 월 마감에서 만들어진다. 원본 보관소가 큐를 다 읽은 뒤에야 마감된다.
		closeWhenReady("2026-01");

		InvoiceService.Invoice january = invoices.find("tenant_A", "2026-01").orElseThrow();
		assertThat(january.exactAmount()).isEqualByComparingTo(new BigDecimal("22.087"));
		assertThat(january.totalAmount()).isEqualByComparingTo(new BigDecimal("22"));

		// 7번은 1월 31일에 요청해 2월 1일에 끝났다. 2월 청구서에 1월 단가로 실린다 (0.95가 아니라 0.8).
		closeWhenReady("2026-02");
		InvoiceService.Invoice february = invoices.find("tenant_A", "2026-02").orElseThrow();
		assertThat(february.exactAmount()).isEqualByComparingTo(new BigDecimal("0.8"));
		assertThat(february.reconciliationStatus()).isEqualTo("MATCHED");

		// 마감된 달을 다시 마감하려 하면 거절되고, 청구서는 새로 만들어지거나 고쳐지지 않는다.
		assertThat(post("/v1/periods/2026-01/close", "").statusCode()).isEqualTo(409);
		assertThat(invoices.find("tenant_A", "2026-01").orElseThrow().invoiceId()).isEqualTo(january.invoiceId());
	}

	private void closeWhenReady(String periodId) throws Exception {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (true) {
			HttpResponse<String> closed = post("/v1/periods/" + periodId + "/close", "");
			if (closed.statusCode() == 200) {
				return;
			}
			if (System.nanoTime() > deadline) {
				throw new AssertionError("not closed: " + closed.body());
			}
			Thread.sleep(300);
		}
	}

	private HttpResponse<String> post(String path, String body) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
		return http.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("condition not met within 60 seconds");
			}
			Thread.sleep(200);
		}
	}
}
