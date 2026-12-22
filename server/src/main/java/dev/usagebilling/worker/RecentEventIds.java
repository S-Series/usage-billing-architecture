package dev.usagebilling.worker;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * 워커가 최근에 처리한 event_id의 기억 (C-29). 곧바로 온 재전송을 DB에 가기 전에 걸러낸다.
 * 사라져도 되는 값이다. 최종 방어선은 processed_events의 기본 키다.
 * 워커의 한 스레드에서만 쓴다.
 */
final class RecentEventIds {

	private record Entry(String eventId, long seenAtMillis) {
	}

	private final long ttlMillis;
	private final Map<String, Long> seen = new HashMap<>();
	private final ArrayDeque<Entry> order = new ArrayDeque<>();

	RecentEventIds(long ttlMillis) {
		this.ttlMillis = ttlMillis;
	}

	boolean contains(String eventId, long nowMillis) {
		expire(nowMillis);
		return seen.containsKey(eventId);
	}

	void remember(String eventId, long nowMillis) {
		if (seen.put(eventId, nowMillis) == null) {
			order.addLast(new Entry(eventId, nowMillis));
		}
	}

	void clear() {
		seen.clear();
		order.clear();
	}

	private void expire(long nowMillis) {
		while (!order.isEmpty() && nowMillis - order.peekFirst().seenAtMillis() >= ttlMillis) {
			seen.remove(order.pollFirst().eventId());
		}
	}
}
