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

	public record BulkRequest(int count) {
	}

	/** 가상 고객의 이벤트를 한꺼번에 보낸다. 바로 돌아오고, 진행 상황은 /v1/overview 의 bulk 에 나온다. */
	@PostMapping("/v1/demo/bulk")
	public ResponseEntity<Map<String, Object>> bulk(@RequestBody BulkRequest request) {
		if (request.count() < 1 || request.count() > BulkSender.MAX_COUNT) {
			return ResponseEntity.badRequest().body(Map.of("error", "count must be 1 ~ " + BulkSender.MAX_COUNT));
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
