package dev.usagebilling.demo;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import dev.usagebilling.event.UsageEvent;
import dev.usagebilling.ingest.IngestService;
import dev.usagebilling.payment.FakePaymentGateway;
import dev.usagebilling.worker.UsageWorker;
import dev.usagebilling.worker.WorkerGroup;
import tools.jackson.databind.ObjectMapper;

/**
 * 시연용 조작. APP_DEMO_ENABLED=true 일 때만 존재한다.
 */
@RestController
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true")
public class DemoController {

	private final IngestService ingest;
	private final ObjectMapper json;
	private final JdbcClient jdbc;
	private final DataSource dataSource;
	private final ObjectProvider<WorkerGroup> worker;
	private final BulkSender bulk;

	public DemoController(IngestService ingest, ObjectMapper json, JdbcClient jdbc, DataSource dataSource,
			ObjectProvider<WorkerGroup> worker, BulkSender bulk) {
		this.bulk = bulk;
		this.ingest = ingest;
		this.json = json;
		this.jdbc = jdbc;
		this.dataSource = dataSource;
		this.worker = worker;
	}

	/** 정답표의 고객과 단가를 준비하고(이미 있으면 그대로 둔다), 일곱 줄을 수집 경로로 넣는다. */
	@PostMapping("/v1/demo/answer-table")
	public Map<String, Object> sendAnswerTable() throws Exception {
		synchronized (this) {
			long seeded = jdbc.sql("SELECT count(*) FROM tenants WHERE tenant_id = 'tenant_A'")
				.query(Long.class)
				.single();
			if (seeded == 0) {
				new ResourceDatabasePopulator(new ClassPathResource("demo/answer-table/seed.sql")).execute(dataSource);
			}
		}
		List<String> lines = new ClassPathResource("demo/answer-table/events.jsonl")
			.getContentAsString(StandardCharsets.UTF_8)
			.lines()
			.filter(l -> !l.isBlank())
			.toList();
		int accepted = 0;
		for (String line : lines) {
			if (ingest.accept(json.readValue(line, UsageEvent.class))) {
				accepted++;
			}
		}
		return Map.of("sent", lines.size(), "accepted", accepted);
	}

	/**
	 * 1월에 끝난 호출 한 건을 지금 보낸다. 1월이 이미 마감됐다면 늦게 도착한 사용량이 된다.
	 * 누를 때마다 event_id가 새것이라 중복으로 걸러지지 않는다.
	 */
	@PostMapping("/v1/demo/late-event")
	public Map<String, Object> sendLateEvent() {
		String eventId = "late-" + System.currentTimeMillis();
		UsageEvent event = new UsageEvent("v1", eventId, "tenant_A", "neon", new UsageEvent.Usage(1000, 500),
				java.time.Instant.parse("2026-01-20T10:00:00Z"), java.time.Instant.parse("2026-01-20T10:00:05Z"),
				UsageEvent.Status.SUCCEEDED, null, null);
		return Map.of("eventId", eventId, "accepted", ingest.accept(event));
	}

	/**
	 * 정답표 4번 호출과 내용이 같은 이벤트를 다른 event_id로 한 번 더 보낸다.
	 * event_id가 달라 중복으로 걸러지지 않고 두 번 청구된다. 번복으로 되돌릴 대상이다.
	 */
	@PostMapping("/v1/demo/double-charge")
	public Map<String, Object> sendDoubleCharge() {
		UsageEvent event = new UsageEvent("v1", DOUBLE_CHARGE_EVENT_ID, "tenant_A", "4-hydrogen",
				new UsageEvent.Usage(417, 276), java.time.Instant.parse("2026-01-20T12:00:00Z"),
				java.time.Instant.parse("2026-01-20T12:00:09Z"), UsageEvent.Status.SUCCEEDED, null, null);
		return Map.of("eventId", DOUBLE_CHARGE_EVENT_ID, "accepted", ingest.accept(event));
	}

	public static final String DOUBLE_CHARGE_EVENT_ID = "evt_answer_4_again";

	/**
	 * 두 번째 고객(tenant_B)의 이벤트 다섯 줄을 보낸다. 100원 미만 청구서를 다음 달과 합쳐 받는 것과
	 * 결제 뒤의 부분 환불을 보여 주기 위한 고객이다. 마지막 줄은 4번 호출이 다른 event_id로 한 번 더 들어온 것이다.
	 * 1월 64.4(64원), 2월 94.2(94원)라서 한 달씩은 최소 결제 금액에 못 미치고 합치면 158원이다.
	 */
	@PostMapping("/v1/demo/tenant-b")
	public Map<String, Object> sendTenantB() throws Exception {
		synchronized (this) {
			long seeded = jdbc.sql("SELECT count(*) FROM tenants WHERE tenant_id = 'tenant_A'")
				.query(Long.class)
				.single();
			if (seeded == 0) {
				// 단가표는 정답표의 것을 그대로 쓴다.
				new ResourceDatabasePopulator(new ClassPathResource("demo/answer-table/seed.sql")).execute(dataSource);
			}
			jdbc.sql("INSERT INTO tenants (tenant_id, name) VALUES ('tenant_B', '고객 B') ON CONFLICT DO NOTHING").update();
		}
		List<String> lines = new ClassPathResource("demo/tenant-b/events.jsonl")
			.getContentAsString(StandardCharsets.UTF_8)
			.lines()
			.filter(l -> !l.isBlank())
			.toList();
		int accepted = 0;
		for (String line : lines) {
			if (ingest.accept(json.readValue(line, UsageEvent.class))) {
				accepted++;
			}
		}
		return Map.of("sent", lines.size(), "accepted", accepted);
	}

	/**
	 * 오류 청구 시연. 세 번째 고객(tenant_C)의 1월 호출을 보낸다. 마지막 호출은 같은 내용이 다른 event_id로
	 * 한 번 더 들어와 두 번 청구된다. 청구액은 total원이 되고 그 가운데 wrong원이 잘못 청구된 몫이다.
	 * 금액은 넣지 않는다. 4-hydrogen 입력 토큰 단가(0.02원)로 그 금액이 나오는 토큰 수를 보낼 뿐이다.
	 */
	@PostMapping("/v1/demo/wrong-charge")
	public ResponseEntity<Map<String, Object>> sendWrongCharge(
			@org.springframework.web.bind.annotation.RequestParam(defaultValue = "16000") long total,
			@org.springframework.web.bind.annotation.RequestParam(defaultValue = "1000") long wrong) throws Exception {
		if (wrong < 1 || total - 2 * wrong < 2 || total > 10_000_000) {
			return ResponseEntity.badRequest()
				.body(Map.of("error", "청구액은 잘못 청구된 금액의 두 배보다 2원 이상 커야 하고 1,000만 원 이하여야 합니다"));
		}
		synchronized (this) {
			long seeded = jdbc.sql("SELECT count(*) FROM tenants WHERE tenant_id = 'tenant_A'")
				.query(Long.class)
				.single();
			if (seeded == 0) {
				new ResourceDatabasePopulator(new ClassPathResource("demo/answer-table/seed.sql")).execute(dataSource);
			}
			jdbc.sql("INSERT INTO tenants (tenant_id, name) VALUES ('tenant_C', '고객 C') ON CONFLICT DO NOTHING").update();
		}
		// 바르게 청구될 몫: 두 번 들어온 호출 한 번(wrong)과 나머지를 둘로 나눈 호출 두 건.
		long rest = total - 2 * wrong;
		long first = rest / 2;
		String prefix = "evt_c_" + total + "_" + wrong + "_";
		List<Object[]> calls = List.of(new Object[] { prefix + "1", first, "2026-01-06T02:00:00Z" },
				new Object[] { prefix + "2", rest - first, "2026-01-13T05:30:00Z" },
				new Object[] { prefix + "3", wrong, "2026-01-21T08:00:00Z" },
				new Object[] { prefix + "3_again", wrong, "2026-01-21T08:00:00Z" });
		int accepted = 0;
		for (Object[] call : calls) {
			java.time.Instant started = java.time.Instant.parse((String) call[2]);
			// 0.02원짜리 토큰 50개가 1원이다.
			UsageEvent event = new UsageEvent("v1", (String) call[0], "tenant_C", "4-hydrogen",
					new UsageEvent.Usage((Long) call[1] * 50, 0), started, started.plusSeconds(20),
					UsageEvent.Status.SUCCEEDED, null, null);
			if (ingest.accept(event)) {
				accepted++;
			}
		}
		return ResponseEntity.ok(Map.of("sent", calls.size(), "accepted", accepted, "tenantId", "tenant_C", "total",
				total, "wrong", wrong, "duplicateEventId", prefix + "3_again"));
	}

	/** 시연 데이터를 모두 지우고 처음 상태로 돌린다. 단가표와 고객은 남는다. */
	@PostMapping("/v1/demo/reset")
	public ResponseEntity<Object> reset() throws Exception {
		if (live.isActive()) {
			return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "운영 시나리오를 끝낸 뒤에 초기화할 수 있습니다"));
		}
		try {
			Object result = reset.reset();
			live.forget();
			return ResponseEntity.ok(result);
		}
		catch (DemoReset.NotNow e) {
			return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
		}
	}

	@org.springframework.beans.factory.annotation.Autowired
	private DemoReset reset;

	@org.springframework.beans.factory.annotation.Autowired
	private LiveOperation live;

	/**
	 * "운영 중이라면". 지난 한 달을 몇 분으로 줄여 평소 트래픽, 피크, 워커 장애, 중복, 대사, 마감, 이월을 차례로 일으킨다.
	 * 바로 돌아오고, 진행 상황은 /v1/overview 의 operation 에 나온다.
	 */
	@PostMapping("/v1/demo/operation/start")
	public ResponseEntity<Map<String, Object>> startOperation() {
		String refused = live.start();
		// 돌릴 지난 달이 남아 있지 않으면, 자동 초기화가 켜진 곳에서는 먼저 초기화하고 시작한다.
		if (refused != null && refused.contains("남아 있지 않습니다") && autoReset.enabled()
				&& autoReset.resetNow("운영 시나리오를 돌릴 지난 달이 없음")) {
			refused = live.start();
		}
		return refused == null ? ResponseEntity.accepted().body(Map.of("started", true))
				: ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", refused));
	}

	/** 자동 초기화가 켜져 있는지, 언제 하는지. */
	@org.springframework.web.bind.annotation.GetMapping("/v1/demo/auto-reset")
	public Map<String, Object> autoResetStatus() {
		return autoReset.status();
	}

	@PostMapping("/v1/demo/operation/pause")
	public Map<String, Object> pauseOperation() {
		live.pause();
		return Map.of("paused", true);
	}

	@PostMapping("/v1/demo/operation/resume")
	public Map<String, Object> resumeOperation() {
		live.resume();
		return Map.of("paused", false);
	}

	/** 끝낸다. 이미 접수된 이벤트는 그대로 처리되고, 시나리오가 죽인 워커는 되살린다. */
	@PostMapping("/v1/demo/operation/stop")
	public Map<String, Object> stopOperation() {
		live.stop();
		return Map.of("stopping", true);
	}

	/** 가짜 결제 회사가 환불 요청을 거절하게 하거나, 다시 받게 한다. */
	@PostMapping("/v1/demo/gateway/refund-failure/{state}")
	public Map<String, Object> refundFailure(@PathVariable String state) {
		return withFake(gateway -> {
			gateway.setFailRefunds(state.equals("on"));
			return Map.of("failingRefunds", gateway.isFailingRefunds());
		});
	}

	/** 가짜 결제 회사가 다음 환불 한 번을 처리는 하되 응답을 잃어버리게 한다. */
	@PostMapping("/v1/demo/gateway/lose-next-refund-response")
	public Map<String, Object> loseNextRefundResponse() {
		return withFake(gateway -> {
			gateway.loseNextRefundResponse();
			return Map.of("armed", true);
		});
	}

	/** 가짜 결제 회사가 다음 결제 확정 한 번을 처리는 하되 응답을 잃어버리게 한다. */
	@PostMapping("/v1/demo/gateway/lose-next-confirm-response")
	public Map<String, Object> loseNextConfirmResponse() {
		return withFake(gateway -> {
			gateway.loseNextConfirmResponse();
			return Map.of("armed", true);
		});
	}

	/** 사고를 일으키는 조작은 가짜 결제 회사를 쓰고 있을 때만 된다. */
	private Map<String, Object> withFake(java.util.function.Function<FakePaymentGateway, Map<String, Object>> action) {
		if (gateways.active() instanceof FakePaymentGateway fake) {
			return action.apply(fake);
		}
		return Map.of("error", "가짜 결제 회사를 쓰고 있지 않습니다");
	}

	@org.springframework.beans.factory.annotation.Autowired
	private dev.usagebilling.payment.PaymentGateways gateways;

	@org.springframework.beans.factory.annotation.Autowired
	private dev.usagebilling.access.Access access;

	@org.springframework.beans.factory.annotation.Autowired
	private AutoReset autoReset;

	public record BulkRequest(int count) {
	}

	/** 가상 고객의 이벤트를 한꺼번에 보낸다. 바로 돌아오고, 진행 상황은 /v1/overview 의 bulk 에 나온다. */
	@PostMapping("/v1/demo/bulk")
	public ResponseEntity<Map<String, Object>> bulk(@RequestBody BulkRequest request,
			jakarta.servlet.http.HttpServletRequest http) {
		if (request.count() < 1 || request.count() > BulkSender.MAX_COUNT) {
			return ResponseEntity.badRequest().body(Map.of("error", "count must be 1 ~ " + BulkSender.MAX_COUNT));
		}
		// 방문자는 한 번에 보낼 수 있는 건수와 일정 시간에 보낼 수 있는 양이 묶여 있다.
		if (dev.usagebilling.access.Access.roleOf(http) != dev.usagebilling.access.Role.OPERATOR) {
			String refused = access.visitors().trySpendBulk(request.count());
			if (refused != null) {
				return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error", refused));
			}
		}
		if (live.isActive()) {
			return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "운영 시나리오가 끝난 뒤에 보낼 수 있습니다"));
		}
		if (!bulk.start(request.count())) {
			return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(Map.of("error", "앞서 보낸 묶음이 아직 모두 반영되지 않았습니다"));
		}
		return ResponseEntity.accepted().body(Map.of("started", true));
	}

	/** 보내는 중인 대량 전송을 멈춘다. 이미 접수된 것은 그대로 처리된다. */
	@PostMapping("/v1/demo/bulk/stop")
	public Map<String, Object> stopBulk() {
		return Map.of("stopped", bulk.cancel());
	}

	/** 대량 전송으로 생긴 가상 고객의 기록만 지운다. 정답표의 고객과 청구서는 건드리지 않는다. */
	@PostMapping("/v1/demo/bulk/clear")
	public ResponseEntity<Map<String, Object>> clearBulk() throws Exception {
		if (bulk.isActive()) {
			return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "대량 전송이 끝난 뒤에 지울 수 있습니다"));
		}
		return ResponseEntity.ok(bulk.clear());
	}

	@PostMapping("/v1/demo/worker/stop")
	public ResponseEntity<Map<String, Object>> stopWorker() {
		return withWorker(WorkerGroup::stop);
	}

	@PostMapping("/v1/demo/worker/start")
	public ResponseEntity<Map<String, Object>> startWorker() {
		return withWorker(WorkerGroup::start);
	}

	/**
	 * 집계 한 행에 토큰 1개를 몰래 더한다. 대사가 이것을 찾아내는지 보기 위한 것이다.
	 * 가상 고객의 행을 먼저 고르고, 없으면 아무 행이나 고른다.
	 */
	@PostMapping("/v1/demo/drift")
	public Map<String, Object> drift() {
		return jdbc.sql("""
				UPDATE usage_sharded u SET amount = u.amount + 1
				  FROM (SELECT * FROM usage_sharded
				         ORDER BY (tenant_id LIKE 'vt\\_%') DESC, ingested_date DESC, tenant_id LIMIT 1) k
				 WHERE u.tenant_id = k.tenant_id AND u.model = k.model AND u.metric_type = k.metric_type
				   AND u.status = k.status AND u.started_hour = k.started_hour AND u.period_id = k.period_id
				   AND u.ingested_date = k.ingested_date AND u.shard_id = k.shard_id
				RETURNING u.tenant_id, u.model, u.metric_type, u.status, u.started_hour, u.period_id,
				          u.ingested_date, u.shard_id
				""").query((rs, n) -> {
			Object[] key = new Object[8];
			for (int c = 0; c < 8; c++) {
				key[c] = rs.getObject(c + 1);
			}
			drifted = key;
			return Map.<String, Object>of("tenantId", rs.getString(1), "model", rs.getString(2), "metricType",
					rs.getString(3), "startedHour", rs.getTimestamp(5).toInstant().toString());
		}).optional().orElse(Map.of("error", "no usage rows"));
	}

	/** 몰래 더한 토큰 1개를 다시 뺀다. */
	@PostMapping("/v1/demo/drift/undo")
	public Map<String, Object> undoDrift() {
		Object[] key = drifted;
		if (key == null) {
			return Map.of("undone", false);
		}
		int n = jdbc.sql("""
				UPDATE usage_sharded SET amount = amount - 1
				 WHERE tenant_id = ? AND model = ? AND metric_type = ? AND status = ? AND started_hour = ?
				   AND period_id = ? AND ingested_date = ? AND shard_id = ? AND amount > 0
				""").params(key).update();
		drifted = null;
		return Map.of("undone", n == 1);
	}

	private volatile Object[] drifted;

	/** 워커 한 대를 강제로 죽인다. 번호는 1부터. */
	@PostMapping("/v1/demo/worker/{number}/kill")
	public ResponseEntity<Map<String, Object>> killOne(@PathVariable int number) {
		return withOne(number, UsageWorker::kill);
	}

	@PostMapping("/v1/demo/worker/{number}/start")
	public ResponseEntity<Map<String, Object>> startOne(@PathVariable int number) {
		return withOne(number, UsageWorker::start);
	}

	private ResponseEntity<Map<String, Object>> withOne(int number, java.util.function.Consumer<UsageWorker> action) {
		WorkerGroup group = worker.getIfAvailable();
		if (group == null || number < 1 || number > group.workers().size()) {
			return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "no such worker"));
		}
		UsageWorker w = group.workers().get(number - 1);
		action.accept(w);
		return ResponseEntity.ok(Map.of("name", w.name(), "running", w.isRunning()));
	}

	private ResponseEntity<Map<String, Object>> withWorker(java.util.function.Consumer<WorkerGroup> action) {
		WorkerGroup w = worker.getIfAvailable();
		if (w == null) {
			return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "worker role is off in this process"));
		}
		action.accept(w);
		return ResponseEntity.ok(Map.of("running", w.isRunning()));
	}
}
