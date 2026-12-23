package dev.usagebilling.worker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.kafka.clients.consumer.CloseOptions;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.ConsumerFactory;

import dev.usagebilling.AppProperties;
import dev.usagebilling.event.UsageEvent;
import tools.jackson.databind.ObjectMapper;

/**
 * 워커 한 대. 큐에서 읽어 구역별로 묶음을 모으고, 묶음이 차거나 시간이 지나면 한 번에 저장한다 (C-06).
 * 책갈피는 큐가 아니라 DB에 있다. 죽었다 살아나면 DB의 책갈피 다음부터 다시 읽는다 (C-08).
 */
public class UsageWorker {

	private static final Logger log = LoggerFactory.getLogger(UsageWorker.class);

	/** 구역 하나에서 아직 저장하지 않은 묶음. */
	private static final class Pending {

		long expectedOffset;
		long lastOffset = -1;
		long firstAddedAtMillis;
		long droppedByMemory;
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
			droppedByMemory = 0;
			events.clear();
			eventIds.clear();
		}
	}

	private final String name;
	private final ConsumerFactory<String, String> consumerFactory;
	private final BatchWriter writer;
	private final ObjectMapper json;
	private final AppProperties props;

	private final Map<TopicPartition, Pending> pending = new HashMap<>();
	private final Map<TopicPartition, RecentEventIds> recent = new HashMap<>();

	private volatile boolean running;
	private volatile boolean killed;
	private volatile List<Integer> assigned = List.of();
	private volatile Consumer<String, String> consumer;
	private Thread thread;

	public UsageWorker(String name, ConsumerFactory<String, String> consumerFactory, BatchWriter writer,
			ObjectMapper json, AppProperties props) {
		this.name = name;
		this.consumerFactory = consumerFactory;
		this.writer = writer;
		this.json = json;
		this.props = props;
	}

	public String name() {
		return name;
	}

	public synchronized void start() {
		if (running) {
			return;
		}
		pending.clear();
		recent.clear();
		killed = false;
		running = true;
		thread = new Thread(this::run, name);
		thread.start();
	}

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

	/**
	 * 시연용. 프로세스가 갑자기 죽은 것처럼 멈춘다. 저장하지 않은 묶음은 버리고, 큐에는 떠난다고 알리지 않는다.
	 * 큐는 응답이 끊긴 것을 보고 정해진 시간 뒤에야 이 워커의 구역을 다른 워커에게 넘긴다.
	 */
	public synchronized void kill() {
		if (!running) {
			return;
		}
		killed = true;
		stop();
	}

	/** 강제로 죽은 상태면 true. 정상적으로 멈춘 것과 구분한다. */
	public boolean isKilled() {
		return killed;
	}

	public boolean isRunning() {
		return running;
	}

	/** 이 워커가 지금 맡고 있는 큐 구역 번호. */
	public List<Integer> assignedPartitions() {
		return assigned;
	}

	private void publishAssigned() {
		assigned = pending.keySet().stream().map(TopicPartition::partition).sorted().toList();
	}

	private void run() {
		Consumer<String, String> c = consumerFactory.createConsumer(props.worker().groupId(), null);
		try {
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
					Map<TopicPartition, Long> ends = c.endOffsets(partitions);
					for (TopicPartition tp : partitions) {
						long offset = writer.loadOrInitOffset(tp.topic(), tp.partition());
						if (offset > ends.getOrDefault(tp, Long.MAX_VALUE)) {
							// 큐가 새로 만들어졌는데 DB의 책갈피는 예전 큐의 위치를 가리킨다.
							// 조용히 맞춰 읽으면 건너뛰거나 다시 읽게 되므로 읽지 않고 멈춘다.
							log.error("bookmark {} of {} is beyond the end of the queue ({}). "
									+ "The queue was replaced; reset the bookmarks before starting the worker.",
									offset, tp, ends.get(tp));
							running = false;
							return;
						}
						c.seek(tp, offset);
						pending.put(tp, new Pending(offset));
						recent.put(tp, new RecentEventIds(props.worker().dedupeMemorySeconds() * 1000));
						log.info("assigned {} from offset {}", tp, offset);
					}
					// 새로 맡은 구역의 기억은 비어 있다. 큐에 남은 이벤트를 다시 읽어 되살린다 (C-08).
					restoreMemory(partitions);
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
			try {
				if (killed) {
					c.close(CloseOptions.timeout(Duration.ZERO)
						.withGroupMembershipOperation(CloseOptions.GroupMembershipOperation.REMAIN_IN_GROUP));
				}
				else {
					c.close();
				}
			}
			catch (Exception e) {
				log.warn("closing consumer of {} failed: {}", name, e.toString());
			}
		}
	}

	/** 기억을 되살리며 다시 읽은 event_id의 수. 이 워커가 시작한 뒤의 합계. */
	public long restoredEventIds() {
		return restoredEventIds;
	}

	private volatile long restoredEventIds;

	/**
	 * 구역의 최근 event_id 기억을 큐에서 되살린다 (C-08).
	 * 책갈피 앞은 모두 저장이 끝난 이벤트다. 그 가운데 기억하는 시간(1분) 안에 큐에 들어온 것만 다시 읽어 event_id를 기억한다.
	 * 집계는 건드리지 않는다. 구역을 읽는 소비자와 따로 둔 소비자로 읽어, 읽는 위치가 섞이지 않게 한다.
	 * 되살리지 못해도 틀리지는 않는다. 그동안의 재전송은 DB의 event_id 기록이 막는다.
	 */
	private void restoreMemory(Collection<TopicPartition> partitions) {
		long now = System.currentTimeMillis();
		long ttl = props.worker().dedupeMemorySeconds() * 1000;
		Map<TopicPartition, Long> from = new HashMap<>();
		Map<TopicPartition, Long> until = new HashMap<>();
		try (Consumer<String, String> reader = consumerFactory.createConsumer(props.worker().groupId() + "-memory",
				name)) {
			Map<TopicPartition, Long> since = new HashMap<>();
			for (TopicPartition tp : partitions) {
				Pending p = pending.get(tp);
				if (p != null && p.expectedOffset > 0) {
					since.put(tp, now - ttl);
					until.put(tp, p.expectedOffset);
				}
			}
			if (since.isEmpty()) {
				return;
			}
			reader.offsetsForTimes(since).forEach((tp, found) -> {
				// found가 없으면 그 시간 안에 들어온 이벤트가 없다.
				long start = found == null ? until.get(tp) : found.offset();
				start = Math.max(start, writer.baselineOffset(tp.topic(), tp.partition()));
				if (start < until.get(tp)) {
					from.put(tp, start);
				}
			});
			if (from.isEmpty()) {
				return;
			}
			reader.assign(from.keySet());
			from.forEach(reader::seek);
			long restored = 0;
			long deadline = now + 10_000;
			while (!from.isEmpty() && System.currentTimeMillis() < deadline) {
				ConsumerRecords<String, String> records = reader.poll(Duration.ofMillis(200));
				for (TopicPartition tp : records.partitions()) {
					RecentEventIds memory = recent.get(tp);
					for (ConsumerRecord<String, String> r : records.records(tp)) {
						if (r.offset() >= until.get(tp)) {
							break;
						}
						// 큐의 키가 event_id다. 큐에 들어온 시각부터 1분을 센다.
						if (r.key() != null && now - r.timestamp() < ttl) {
							memory.remember(r.key(), Math.min(r.timestamp(), now));
							restored++;
						}
					}
				}
				from.keySet().removeIf(tp -> reader.position(tp) >= until.get(tp));
				reader.assign(from.keySet());
			}
			restoredEventIds += restored;
			log.info("{} restored {} recent event ids for {}", name, restored, partitions);
		}
		catch (Exception e) {
			log.warn("{} could not restore recent event ids for {}: {}", name, partitions, e.toString());
		}
	}

	/** 시연용 초기화 뒤에 부른다. 조금 전에 본 event_id의 기억을 버린다. 워커 스레드가 다음 이벤트를 볼 때 반영된다. */
	public void forgetRecentEventIds() {
		forgetRequested = true;
	}

	private volatile boolean forgetRequested;

	private void accept(TopicPartition tp, Pending p, ConsumerRecord<String, String> r, long now) {
		if (forgetRequested) {
			forgetRequested = false;
			recent.values().forEach(RecentEventIds::clear);
		}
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
			p.droppedByMemory++;
			return;
		}
		p.events.add(event);
	}

	private void flush(Consumer<String, String> c, TopicPartition tp, Pending p) {
		long next = p.lastOffset + 1;
		boolean saved;
		try {
			saved = writer.write(tp.topic(), tp.partition(), p.expectedOffset, next, p.events, p.droppedByMemory);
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
			// 그 사이 다른 워커가 저장한 구간은 내 기억에 없다. 큐에서 다시 읽어 채운다.
			restoreMemory(List.of(tp));
		}
	}
}
