package dev.usagebilling.access;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.BooleanSupplier;

/**
 * 방문자의 시연이 서로 엉키지 않게 하고, 횟수와 건수를 묶는다.
 * 시스템은 하나뿐이라 한 번에 한 방문자만 시연한다. 먼저 누른 방문자가 자리를 잡고, 마지막 조작 뒤 잠깐 지나면 자리가 풀린다.
 * 운영 시나리오가 도는 동안에는 그것을 시작한 방문자가 자리를 계속 가진다.
 */
public class VisitorGate {

	static final Duration SEAT = Duration.ofSeconds(45);
	static final int ACTIONS_PER_MINUTE = 40;
	static final int OPERATIONS_PER_HOUR = 6;
	public static final int BULK_PER_CALL = 20_000;
	static final int BULK_PER_TEN_MINUTES = 200_000;

	private record Spent(Instant at, int amount) {
	}

	private final Clock clock;
	private final BooleanSupplier operationRunning;
	private String seatOwner;
	private Instant seatUntil = Instant.MIN;
	private final Deque<Instant> actions = new ArrayDeque<>();
	private final Deque<Instant> operations = new ArrayDeque<>();
	private final Deque<Spent> bulk = new ArrayDeque<>();

	public VisitorGate(Clock clock, BooleanSupplier operationRunning) {
		this.clock = clock;
		this.operationRunning = operationRunning;
	}

	/** 방문자의 시연 조작 한 번. 해도 되면 null, 아니면 거절하는 이유. */
	public synchronized String tryAct(String visitorId, boolean startsOperation) {
		Instant now = clock.instant();
		if (visitorId == null || visitorId.isBlank() || visitorId.length() > 64) {
			return "방문자 표시가 없습니다. 화면을 새로 고친 뒤 다시 눌러 주세요";
		}
		boolean taken = seatOwner != null && !seatOwner.equals(visitorId)
				&& (now.isBefore(seatUntil) || operationRunning.getAsBoolean());
		if (taken) {
			return "다른 방문자가 시연하고 있습니다. 잠시 뒤 다시 눌러 주세요";
		}
		drop(actions, now.minus(Duration.ofMinutes(1)));
		if (actions.size() >= ACTIONS_PER_MINUTE) {
			return "시연 조작이 너무 잦습니다. 1분 뒤 다시 눌러 주세요";
		}
		if (startsOperation) {
			drop(operations, now.minus(Duration.ofHours(1)));
			if (operations.size() >= OPERATIONS_PER_HOUR) {
				return "운영 시나리오는 한 시간에 " + OPERATIONS_PER_HOUR + "번까지 돌릴 수 있습니다";
			}
			operations.add(now);
		}
		actions.add(now);
		seatOwner = visitorId;
		seatUntil = now.plus(SEAT);
		return null;
	}

	/** 방문자의 대량 전송 건수. 해도 되면 null. */
	public synchronized String trySpendBulk(int count) {
		Instant now = clock.instant();
		if (count > BULK_PER_CALL) {
			return "방문자는 한 번에 " + BULK_PER_CALL + "건까지 보낼 수 있습니다";
		}
		while (!bulk.isEmpty() && bulk.peekFirst().at().isBefore(now.minus(Duration.ofMinutes(10)))) {
			bulk.removeFirst();
		}
		int spent = bulk.stream().mapToInt(Spent::amount).sum();
		if (spent + count > BULK_PER_TEN_MINUTES) {
			return "방문자가 보낼 수 있는 양을 다 썼습니다. 10분 뒤 다시 눌러 주세요";
		}
		bulk.add(new Spent(now, count));
		return null;
	}

	private static void drop(Deque<Instant> times, Instant before) {
		while (!times.isEmpty() && times.peekFirst().isBefore(before)) {
			times.removeFirst();
		}
	}
}
