package dev.usagebilling.payment;

import java.util.Locale;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 토스페이먼츠 키. 환경 변수 TOSS_CLIENT_KEY, TOSS_SECRET_KEY 또는 저장소 맨 위의 .env 파일에서 받는다.
 * 테스트 키(test_ 로 시작)만 받는다. 실제 돈이 움직이는 키가 들어오면 서버가 뜨지 않는다.
 * 키 값은 어디에도 출력하지 않는다. 오류 문구와 toString에도 넣지 않는다.
 */
@Component
public class TossKeys {

	public enum State {
		/** 값이 비어 있다. */
		MISSING,
		/** .env.example의 더미값 그대로다. */
		DUMMY,
		/** 테스트 키가 들어 있다. */
		TEST
	}

	private final String clientKey;

	private final String secretKey;

	private final State state;

	public TossKeys(@Value("${app.toss.client-key:}") String clientKey,
			@Value("${app.toss.secret-key:}") String secretKey) {
		this.clientKey = clientKey == null ? "" : clientKey.trim();
		this.secretKey = secretKey == null ? "" : secretKey.trim();
		requireTestKey("TOSS_CLIENT_KEY", this.clientKey);
		requireTestKey("TOSS_SECRET_KEY", this.secretKey);
		State client = stateOf(this.clientKey);
		State secret = stateOf(this.secretKey);
		if (client == State.TEST && secret == State.TEST) {
			requirePrefix("TOSS_CLIENT_KEY", this.clientKey, "test_ck_");
			requirePrefix("TOSS_SECRET_KEY", this.secretKey, "test_sk_");
			this.state = State.TEST;
		}
		else if (client == State.MISSING && secret == State.MISSING) {
			this.state = State.MISSING;
		}
		else if (client == State.TEST || secret == State.TEST) {
			throw new IllegalStateException("토스 키는 TOSS_CLIENT_KEY와 TOSS_SECRET_KEY를 둘 다 넣어야 합니다. 하나만 들어 있습니다");
		}
		else {
			this.state = State.DUMMY;
		}
	}

	private static void requireTestKey(String name, String value) {
		if (!value.isEmpty() && !value.startsWith("test_")) {
			throw new IllegalStateException(name + "는 test_ 로 시작하는 테스트 키만 받습니다. 실제 결제 키는 넣지 마세요");
		}
	}

	private static void requirePrefix(String name, String value, String prefix) {
		if (!value.startsWith(prefix)) {
			throw new IllegalStateException(name + "는 " + prefix
					+ " 로 시작해야 합니다. 개발자센터의 \"API 개별 연동 키\"에 있는 테스트 키인지 확인해 주세요 (결제위젯 키는 쓰지 않습니다)");
		}
	}

	private static State stateOf(String value) {
		if (value.isEmpty()) {
			return State.MISSING;
		}
		return value.toLowerCase(Locale.ROOT).contains("dummy") ? State.DUMMY : State.TEST;
	}

	public State state() {
		return state;
	}

	public boolean usable() {
		return state == State.TEST;
	}

	/** 결제창을 여는 공개 키. 브라우저에 내려가도 되는 값이다. */
	public String clientKey() {
		return clientKey;
	}

	/** 서버만 쓰는 비밀 키. 로그나 응답에 넣지 않는다. */
	String secretKey() {
		return secretKey;
	}

	@Override
	public String toString() {
		return "TossKeys[" + state + "]";
	}
}
