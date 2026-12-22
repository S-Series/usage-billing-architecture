package dev.usagebilling.ingest;

import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import dev.usagebilling.event.UsageEvent;
import jakarta.validation.Valid;

/**
 * 수집 서버. 무거운 일을 하지 않고 큐에 넣은 뒤, 큐가 받았다고 확인한 시점에 접수 확인(ACK)을 돌려준다.
 */
@RestController
@ConditionalOnProperty(name = "app.role.ingest", havingValue = "true", matchIfMissing = true)
public class IngestController {

	private final IngestService ingest;

	public IngestController(IngestService ingest) {
		this.ingest = ingest;
	}

	@PostMapping("/v1/events")
	public ResponseEntity<Map<String, String>> ingest(@Valid @RequestBody UsageEvent event) {
		if (ingest.accept(event)) {
			return ResponseEntity.accepted().body(Map.of("event_id", event.eventId(), "status", "accepted"));
		}
		// ACK를 주지 않는다. 보낸 쪽은 같은 event_id로 다시 보낸다.
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
			.body(Map.of("event_id", event.eventId(), "status", "not_accepted"));
	}
}
