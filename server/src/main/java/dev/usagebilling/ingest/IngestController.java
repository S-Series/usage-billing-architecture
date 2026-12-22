package dev.usagebilling.ingest;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import dev.usagebilling.AppProperties;
import dev.usagebilling.event.UsageEvent;
import jakarta.validation.Valid;
import tools.jackson.databind.ObjectMapper;

/**
 * 수집 서버. 무거운 일을 하지 않고 큐에 넣은 뒤, 큐가 받았다고 확인한 시점에 접수 확인(ACK)을 돌려준다.
 */
@RestController
@ConditionalOnProperty(name = "app.role.ingest", havingValue = "true", matchIfMissing = true)
public class IngestController {

	private static final Logger log = LoggerFactory.getLogger(IngestController.class);

	private final KafkaTemplate<String, String> kafka;
	private final ObjectMapper json;
	private final Clock clock;
	private final AppProperties props;

	public IngestController(KafkaTemplate<String, String> kafka, ObjectMapper json, Clock clock, AppProperties props) {
		this.kafka = kafka;
		this.json = json;
		this.clock = clock;
		this.props = props;
	}

	@PostMapping("/v1/events")
	public ResponseEntity<Map<String, String>> ingest(@Valid @RequestBody UsageEvent incoming) {
		UsageEvent event = incoming.withIngestedAt(clock.instant());
		String payload = json.writeValueAsString(event);
		try {
			// 키가 event_id라서 큐 구역은 event_id로 고르게 나뉘고 (C-28), 같은 event_id는 늘 같은 구역으로 간다.
			kafka.send(props.topic(), event.eventId(), payload)
				.get(props.ingest().ackTimeoutMs(), TimeUnit.MILLISECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return notAccepted(event.eventId());
		}
		catch (Exception e) {
			// ACK를 주지 않는다. 보낸 쪽은 같은 event_id로 다시 보낸다.
			log.warn("event {} not accepted: {}", event.eventId(), e.toString());
			return notAccepted(event.eventId());
		}
		return ResponseEntity.accepted().body(Map.of("event_id", event.eventId(), "status", "accepted"));
	}

	private static ResponseEntity<Map<String, String>> notAccepted(String eventId) {
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
			.body(Map.of("event_id", eventId, "status", "not_accepted"));
	}
}
