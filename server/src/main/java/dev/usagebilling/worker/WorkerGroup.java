package dev.usagebilling.worker;

import java.util.List;
import java.util.stream.IntStream;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.stereotype.Component;

import dev.usagebilling.AppProperties;
import tools.jackson.databind.ObjectMapper;

/**
 * 이 프로그램 안에서 도는 워커들. 워커는 서로 모르고, 큐가 구역을 나눠 준다.
 * 같은 구역을 두 워커가 잠깐 함께 쥐더라도 책갈피의 조건부 갱신이 한쪽만 통과시킨다.
 */
@Component
@ConditionalOnProperty(name = "app.role.worker", havingValue = "true", matchIfMissing = true)
public class WorkerGroup implements SmartLifecycle {

	private final List<UsageWorker> workers;

	public WorkerGroup(ConsumerFactory<String, String> consumerFactory, BatchWriter writer, ObjectMapper json,
			AppProperties props) {
		this.workers = IntStream.rangeClosed(1, Math.max(1, props.worker().count()))
			.mapToObj(i -> new UsageWorker("usage-worker-" + i, consumerFactory, writer, json, props))
			.toList();
	}

	public List<UsageWorker> workers() {
		return workers;
	}

	@Override
	public void start() {
		workers.forEach(UsageWorker::start);
	}

	@Override
	public void stop() {
		workers.parallelStream().forEach(UsageWorker::stop);
	}

	@Override
	public boolean isRunning() {
		return workers.stream().anyMatch(UsageWorker::isRunning);
	}
}
