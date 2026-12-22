package dev.usagebilling;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(String topic, int topicPartitions, Worker worker, Ingest ingest) {

	public record Worker(String groupId, int count, int maxBatchSize, long lingerMs, long dedupeMemorySeconds) {
	}

	public record Ingest(long ackTimeoutMs) {
	}
}
