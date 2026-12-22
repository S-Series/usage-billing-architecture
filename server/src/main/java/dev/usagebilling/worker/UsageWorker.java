package dev.usagebilling.worker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.stereotype.Component;

import dev.usagebilling.AppProperties;
import dev.usagebilling.event.UsageEvent;
import tools.jackson.databind.ObjectMapper;

/**
 * 워커. 큐에서 읽어 구역별로 묶음을 모으고, 묶음이 차거나 시간이 지나면 한 번에 저장한다 (C-06).
 * 책갈피는 큐가 아니라 DB에 있다. 죽었다 살아나면 DB의 책갈피 다음부터 다시 읽는다 (C-08).
 */
@Component
@ConditionalOnProperty(name = "app.role.worker", havingValue = "true", matchIfMissing = true)
public class UsageWorker implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(UsageWorker.class);

	/** 구역 하나에서 아직 저장하지 않은 묶음. */
	private static final class Pending {

		long expectedOffset;
		long lastOffset = -1;
		long firstAddedAtMillis;
		final List<UsageEvent> events = new ArrayList<>();
		final Set<String> eventIds = new HashSet<>();

		Pending(long expectedOffset) {
			this.expectedOffset = expectedOffset;
		}

		boolean hasRecords() {
			return lastOffset >= 0;
		}

		void resetTo(long offset) {
			expectedOffset = offset;
			lastOffset = -1;
			events.clear();
			eventIds.clear();
		}
	}

	private final ConsumerFactory<String, String> consumerFactory;
	private final BatchWriter writer;
	private final ObjectMapper json;
	private final AppProperties props;

	private final Map<TopicPartition, Pending> pending = new HashMap<>();
	private final Map<TopicPartition, RecentEventIds> recent = new HashMap<>();

	private volatile boolean running;
	private volatile List<Integer> assigned = List.of();
	private volatile Consumer<String, String> consumer;
	private Thread thread;

	public UsageWorker(ConsumerFactory<String, String> consumerFactory, BatchWriter writer, ObjectMapper json,
			AppProperties props) {
		this.consumerFactory = consumerFactory;
		this.writer = writer;
		this.json = json;
		this.props = props;
	}

	@Override
	public synchronized void start() {
		if (running) {
			return;
		}
		pending.clear();
		recent.clear();
		running = true;
		thread = new Thread(this::run, "usage-worker");
		thread.start();
	}

	@Override
	public synchronized void stop() {
		running = false;
		Consumer<String, String> c = consumer;
		if (c != null) {
			c.wakeup();
		}
		if (thread != null) {
			try {
				thread.join(10_000);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	private void run() {
		try (Consumer<String, String> c = consumerFactory.createConsumer(props.worker().groupId(), null)) {
			consumer = c;
			c.subscribe(List.of(props.topic()), new ConsumerRebalanceListener() {
				@Override
				public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
					// 저장하지 않은 묶음은 버린다. 구역을 이어받은 워커가 DB의 책갈피부터 다시 읽는다.
					partitions.forEach(tp -> {
						pending.remove(tp);
						recent.remove(tp);
					});
					publishAssigned();
				}

				@Override
				public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
					for (TopicPartition tp : partitions) {
						long offset = writer.loadOrInitOffset(tp.topic(), tp.partition());
						c.seek(tp, offset);
						pending.put(tp, new Pending(offset));
						recent.put(tp, new RecentEventIds(props.worker().dedupeMemorySeconds() * 1000));
						log.info("assigned {} from offset {}", tp, offset);
					}
					publishAssigned();
				}
			});
			while (running) {
				ConsumerRecords<String, String> records = c.poll(Duration.ofMillis(100));
				long now = System.currentTimeMillis();
				for (TopicPartition tp : records.partitions()) {
					Pending p = pending.get(tp);
					if (p == null) {
						continue;
					}
					for (ConsumerRecord<String, String> r : records.records(tp)) {
						accept(tp, p, r, now);
					}
				}
				for (Map.Entry<TopicPartition, Pending> en : pending.entrySet()) {
					Pending p = en.getValue();
					boolean full = p.events.size() >= props.worker().maxBatchSize();
					boolean waitedEnough = now - p.firstAddedAtMillis >= props.worker().lingerMs();
					if (p.hasRecords() && (full || waitedEnough)) {
						flush(c, en.getKey(), p);
					}
				}
			}
		}
		catch (WakeupException e) {
			// 종료 신호
		}
		catch (Exception e) {
			log.error("worker stopped by error", e);
		}
		finally {
			running = false;
			consumer = null;
			assigned = List.of();
		}
	}

	/** 이 워커가 지금 맡고 있는 큐 구역 번호. */
	public List<Integer> assignedPartitions() {
		return assigned;
	}

	private void publishAssigned() {
		assigned = pending.keySet().stream().map(TopicPartition::partition).sorted().toList();
	}

	private void accept(TopicPartition tp, Pending p, ConsumerRecord<String, String> r, long now) {
		if (!p.hasRecords()) {
			p.firstAddedAtMillis = now;
		}
		p.lastOffset = r.offset();
		UsageEvent event;
		try {
			event = json.readValue(r.value(), UsageEvent.class);
		}
		catch (Exception e) {
			// 깨진 이벤트 격리(dead_letter_events)는 다음 단계에서 붙인다. 지금은 기록만 남기고 지나간다.
			log.error("unreadable event at {} offset {}: {}", tp, r.offset(), e.toString());
			return;
		}
		// 곧바로 온 재전송은 여기서 걸러진다 (C-29). 같은 event_id는 늘 같은 구역으로 온다.
		if (recent.get(tp).contains(event.eventId(), now) || !p.eventIds.add(event.eventId())) {
			return;
		}
		p.events.add(event);
	}

	private void flush(Consumer<String, String> c, TopicPartition tp, Pending p) {
		long next = p.lastOffset + 1;
		boolean saved;
		try {
			saved = writer.write(tp.topic(), tp.partition(), p.expectedOffset, next, p.events);
		}
		catch (Exception e) {
			// 트랜잭션이 취소됐으므로 책갈피도 그대로다. 같은 위치부터 다시 읽는다.
			log.error("batch for {} failed, retrying from offset {}", tp, p.expectedOffset, e);
			c.seek(tp, p.expectedOffset);
			p.resetTo(p.expectedOffset);
			return;
		}
		if (saved) {
			long now = System.currentTimeMillis();
			RecentEventIds memory = recent.get(tp);
			p.eventIds.forEach(id -> memory.remember(id, now));
			p.resetTo(next);
		}
		else {
			// 책갈피가 내가 알던 위치가 아니다. 다른 워커가 이 구간을 이미 저장했다. DB의 위치를 따른다.
			long current = writer.loadOrInitOffset(tp.topic(), tp.partition());
			log.warn("batch for {} rejected: expected offset {}, current {}", tp, p.expectedOffset, current);
			c.seek(tp, current);
			recent.get(tp).clear();
			p.resetTo(current);
		}
	}
}
