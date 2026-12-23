package dev.usagebilling.access;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 운영자 비밀번호 확인. 비밀번호는 환경 변수 APP_OPERATOR_PASSWORD 로만 받고, 켜질 때 해시만 남긴다.
 * 비교는 해시끼리, 걸리는 시간이 값에 따라 달라지지 않게 한다. 연속으로 틀리면 잠깐 막는다.
 * 비밀번호를 주지 않으면 운영자로 들어갈 방법이 없다.
 */
@Component
public class OperatorLogin {

	public enum Result {
		OK, WRONG, LOCKED, NOT_CONFIGURED
	}

	static final int MAX_FAILURES = 5;
	static final Duration LOCK = Duration.ofSeconds(60);

	private final byte[] expected;
	private final Clock clock;
	private int failures;
	private Instant lockedUntil = Instant.MIN;

	@org.springframework.beans.factory.annotation.Autowired
	public OperatorLogin(@Value("${app.auth.operator-password:}") String password) {
		this(password, Clock.systemUTC());
	}

	OperatorLogin(String password, Clock clock) {
		this.expected = password == null || password.isBlank() ? null : hash(password);
		this.clock = clock;
	}

	public boolean configured() {
		return expected != null;
	}

	public synchronized Result check(String given) {
		if (expected == null) {
			return Result.NOT_CONFIGURED;
		}
		if (clock.instant().isBefore(lockedUntil)) {
			return Result.LOCKED;
		}
		if (given != null && MessageDigest.isEqual(expected, hash(given))) {
			failures = 0;
			return Result.OK;
		}
		if (++failures >= MAX_FAILURES) {
			failures = 0;
			lockedUntil = clock.instant().plus(LOCK);
		}
		return Result.WRONG;
	}

	public synchronized long lockedSeconds() {
		return Math.max(0, Duration.between(clock.instant(), lockedUntil).toSeconds());
	}

	private static byte[] hash(String value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
