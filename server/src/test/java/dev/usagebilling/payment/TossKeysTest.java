package dev.usagebilling.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** 토스 키는 테스트 키만 받고, 더미값이면 쓰지 않으며, 어떤 경우에도 값을 내보내지 않는다. */
class TossKeysTest {

	@Test
	void emptyOrDummyKeysAreNotUsable() {
		assertThat(new TossKeys("", "").state()).isEqualTo(TossKeys.State.MISSING);
		assertThat(new TossKeys(null, null).usable()).isFalse();
		TossKeys dummy = new TossKeys("test_ck_dummy", "test_sk_dummy");
		assertThat(dummy.state()).isEqualTo(TossKeys.State.DUMMY);
		assertThat(dummy.usable()).isFalse();
	}

	@Test
	void testKeysAreUsable() {
		TossKeys keys = new TossKeys(" test_ck_abcDEF123 ", "test_sk_abcDEF123");
		assertThat(keys.usable()).isTrue();
		assertThat(keys.clientKey()).isEqualTo("test_ck_abcDEF123");
		assertThat(keys.toString()).doesNotContain("abcDEF123");
	}

	@Test
	void liveKeysStopTheServerWithoutLeakingTheValue() {
		assertThatThrownBy(() -> new TossKeys("test_ck_abc", "live_sk_SECRETVALUE"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("TOSS_SECRET_KEY")
			.hasMessageContaining("test_")
			.satisfies(e -> assertThat(e.getMessage()).doesNotContain("SECRETVALUE"));
		assertThatThrownBy(() -> new TossKeys("live_ck_abc", "test_sk_abc")).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void widgetKeysAndHalfConfiguredKeysAreRefused() {
		// 결제위젯 키(test_gck_, test_gsk_)는 이 연동 방식과 맞지 않는다.
		assertThatThrownBy(() -> new TossKeys("test_gck_abc", "test_gsk_abc")).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("API 개별 연동 키");
		assertThatThrownBy(() -> new TossKeys("test_ck_abc", "")).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("둘 다");
	}
}
