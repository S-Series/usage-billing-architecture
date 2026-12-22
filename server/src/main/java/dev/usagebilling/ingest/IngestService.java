package dev.usagebilling.ingest;

import java.time.Clock;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import dev.usagebilling.AppProperties;
import dev.usagebilling.event.UsageEvent;
import tools.jackson.databind.ObjectMapper;

/**
 * 이벤트를 큐에 넣는다. 큐가 받았다고 확인해야 접수된 것이다.
 */
@Service
public class IngestService {

	private static final Logger log = LoggerFactory.getLogger(IngestService.class);

	private final KafkaTemplate<String, String> kafka;
	private final ObjectMapper json;
	private final Clock clock;
	private final AppProperties props;

	public IngestService(KafkaTemplate<String, String> kafka, ObjectMapper json, Clock clock, AppProperties props) {
		this.kafka = kafka;
		this.json = json;
		this.clock = clock;
		this.props = props;
	}

	/** @return 큐가 받았다고 확인했으면 true. false면 보낸 쪽이 같은 event_id로 다시 보내야 한다. */
	public boolean accept(UsageEvent incoming) {
		try {
			return acceptAsync(incoming).get(props.ingest().ackTimeoutMs(), TimeUnit.MILLISECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
		catch (Exception e) {
			log.warn("event {} not accepted: {}", incoming.eventId(), e.toString());
			return false;
		}
	}

	/** 큐의 확인을 기다리지 않고 돌아온다. 결과는 큐가 받았다고 확인했을 때 true로 채워진다. */
	public CompletableFuture<Boolean> acceptAsync(UsageEvent incoming) {
		// 도착 시각은 서버가 붙인다.
		UsageEvent event = incoming.withIngestedAt(clock.instant());
		String payload = json.writeValueAsString(event);
		// 키가 event_id라서 큐 구역은 event_id로 고르게 나뉘고 (C-28), 같은 event_id는 늘 같은 구역으로 간다.
		return kafka.send(props.topic(), event.eventId(), payload).handle((result, error) -> error == null);
	}
}
