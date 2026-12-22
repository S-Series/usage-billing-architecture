package dev.usagebilling.archive;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.apache.kafka.clients.consumer.Consumer;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 원본 보관(트랙 B). 워커와 같은 큐를 따로 읽어 이벤트를 고치지 않고 그대로 보관소에 쌓는다.
 * 집계하는 쪽과 코드도 책갈피도 나누어, 한쪽이 틀려도 다른 쪽이 같이 틀리지 않게 한다.
 */
@Component
@ConditionalOnProperty(name = "app.role.archiver", havingValue = "true", matchIfMissing = true)
public class Archiver implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(Archiver.class);

	private static final int FLUSH_RECORDS = 20_000;

	private static final long FLUSH_MS = 1_000;

	private final ConsumerFactory<String, String> consumerFactory;

	private final RawArchive archive;

	private final ObjectMapper json;

	private final AppProperties props;

	private volatile boolean running;

	private volatile Consumer<String, String> consumer;

	private Thread thread;

	private static final class Pending {

		long firstOffset = -1;

		long lastOffset;

		long since;

		int count;

		final Map<LocalDate, List<String>> lines = new TreeMap<>();

	}

	public Archiver(ConsumerFactory<String, String> consumerFactory, RawArchive archive, ObjectMapper json,
			AppProperties props) {
		this.consumerFactory = consumerFactory;
		this.archive = archive;
		this.json = json;
		this.props = props;
	}

	@Override
	public synchronized void start() {
		if (running) {
			return;
		}
		running = true;
		thread = new Thread(this::run, "usage-archiver");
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
		Consumer<String, String> c = consumerFactory.createConsumer("usage-archiver", null);
		Map<TopicPartition, Pending> pending = new HashMap<>();
		try {
			consumer = c;
			List<TopicPartition> partitions = new ArrayList<>();
			for (int p = 0; p < props.topicPartitions(); p++) {
				partitions.add(new TopicPartition(props.topic(), p));
			}
			// 보관소 하나를 프로그램 하나가 채운다. 구역을 나눠 받지 않고 전부 읽는다.
			c.assign(partitions);
			Map<TopicPartition, Long> ends = c.endOffsets(partitions);
			for (TopicPartition tp : partitions) {
				long next = archive.nextOffset(tp.partition());
				if (next > ends.getOrDefault(tp, Long.MAX_VALUE)) {
					log.error("archive position {} of {} is beyond the end of the queue ({}). "
							+ "The queue was replaced; the archive of the old queue must be moved away first.", next,
							tp, ends.get(tp));
					return;
				}
				c.seek(tp, next);
				pending.put(tp, new Pending());
			}
			while (running) {
				ConsumerRecords<String, String> records = c.poll(Duration.ofMillis(200));
				long now = System.currentTimeMillis();
				for (TopicPartition tp : records.partitions()) {
					Pending p = pending.get(tp);
					for (ConsumerRecord<String, String> r : records.records(tp)) {
						if (p.firstOffset < 0) {
							p.firstOffset = r.offset();
							p.since = now;
						}
						p.lastOffset = r.offset();
						p.count++;
						p.lines.computeIfAbsent(arrivalDate(r), d -> new ArrayList<>()).add(r.value());
					}
				}
				for (var entry : pending.entrySet()) {
					Pending p = entry.getValue();
					if (p.count >= FLUSH_RECORDS || (p.count > 0 && now - p.since >= FLUSH_MS)) {
						flush(entry.getKey(), p);
					}
				}
			}
		}
		catch (WakeupException e) {
			// 멈추라는 신호
		}
		catch (Exception e) {
			log.error("archiver stopped", e);
		}
		finally {
			try {
				pending.forEach((tp, p) -> {
					if (p.count > 0) {
						flush(tp, p);
					}
				});
			}
			catch (Exception e) {
				log.warn("last flush of the archiver failed: {}", e.toString());
			}
			running = false;
			consumer = null;
			c.close();
		}
	}

	private void flush(TopicPartition tp, Pending p) {
		archive.append(tp.partition(), p.firstOffset, p.lastOffset, p.lines);
		p.firstOffset = -1;
		p.count = 0;
		p.lines.clear();
	}

	/** 도착 날짜(UTC). 읽을 수 없는 이벤트는 큐에 들어온 시각의 날짜에 둔다. */
	private LocalDate arrivalDate(ConsumerRecord<String, String> r) {
		try {
			JsonNode at = json.readTree(r.value()).get("ingested_at");
			if (at != null && at.isString()) {
				return Instant.parse(at.asString()).atOffset(ZoneOffset.UTC).toLocalDate();
			}
		}
		catch (Exception e) {
			// 아래에서 큐 시각으로 정한다
		}
		return Instant.ofEpochMilli(r.timestamp()).atOffset(ZoneOffset.UTC).toLocalDate();
	}
}
