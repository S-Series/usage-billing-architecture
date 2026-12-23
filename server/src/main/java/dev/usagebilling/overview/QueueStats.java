package dev.usagebilling.overview;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

import dev.usagebilling.AppProperties;

/**
 * 큐의 현재 상태. 구역의 끝 위치는 큐에서, 책갈피와 건수는 DB에서 읽는다.
 */
@Component
public class QueueStats implements DisposableBean {

	public record Partition(int partition, long endOffset, long bookmark, long applied, long duplicates,
			long baseline) {
	}

	public record Queue(long accepted, long consumed, long waiting, long applied, long duplicates,
			List<Partition> partitions) {
	}

	private final KafkaAdmin kafkaAdmin;
	private Admin admin;
	private final JdbcClient jdbc;
	private final AppProperties props;

	public QueueStats(KafkaAdmin kafkaAdmin, JdbcClient jdbc, AppProperties props) {
		this.kafkaAdmin = kafkaAdmin;
		this.jdbc = jdbc;
		this.props = props;
	}

	public Queue read() throws Exception {
		Map<TopicPartition, OffsetSpec> request = new HashMap<>();
		for (int p = 0; p < props.topicPartitions(); p++) {
			request.put(new TopicPartition(props.topic(), p), OffsetSpec.latest());
		}
		var ends = admin().listOffsets(request).all().get(5, TimeUnit.SECONDS);
		Map<Integer, long[]> rows = new HashMap<>();
		jdbc.sql("""
				SELECT partition_no, next_offset, applied_count, duplicate_count, baseline_offset
				  FROM queue_offsets WHERE topic = :topic
				""")
			.param("topic", props.topic())
			.query((rs, n) -> rows.put(rs.getInt(1), new long[] { rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5) }))
			.list();
		long[] none = new long[4];
		List<Partition> partitions = ends.entrySet().stream().map(e -> {
			long[] row = rows.getOrDefault(e.getKey().partition(), none);
			return new Partition(e.getKey().partition(), e.getValue().offset(), row[0], row[1], row[2], row[3]);
		}).sorted(Comparator.comparingInt(Partition::partition)).toList();
		// 건수는 기준점(시연용 초기화가 적어 둔 위치) 뒤의 것만 센다.
		long accepted = partitions.stream().mapToLong(p -> Math.max(0, p.endOffset() - p.baseline())).sum();
		long consumed = partitions.stream().mapToLong(p -> Math.max(0, p.bookmark() - p.baseline())).sum();
		return new Queue(accepted, consumed, accepted - consumed,
				partitions.stream().mapToLong(Partition::applied).sum(),
				partitions.stream().mapToLong(Partition::duplicates).sum(), partitions);
	}

	/** 큐에 묻는 연결. 처음 쓸 때 만들고, 닫은 뒤에 다시 쓰면 새로 만든다. */
	private synchronized Admin admin() {
		if (admin == null) {
			admin = Admin.create(kafkaAdmin.getConfigurationProperties());
		}
		return admin;
	}

	/** 큐에 쌓인 것을 지금의 끝까지 지운다. 끝 위치는 그대로라서 책갈피와 건수는 달라지지 않는다. */
	public void trimToEnd() throws Exception {
		Map<TopicPartition, OffsetSpec> request = new HashMap<>();
		for (int p = 0; p < props.topicPartitions(); p++) {
			request.put(new TopicPartition(props.topic(), p), OffsetSpec.latest());
		}
		Map<TopicPartition, org.apache.kafka.clients.admin.RecordsToDelete> upTo = new HashMap<>();
		admin().listOffsets(request).all().get(5, TimeUnit.SECONDS).forEach((tp, end) -> upTo.put(tp,
				org.apache.kafka.clients.admin.RecordsToDelete.beforeOffset(end.offset())));
		admin().deleteRecords(upTo).all().get(10, TimeUnit.SECONDS);
	}

	public synchronized void close() {
		if (admin != null) {
			admin.close();
			admin = null;
		}
	}

	@Override
	public void destroy() {
		close();
	}
}
