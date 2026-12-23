package dev.usagebilling.access;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 입장권. 서버만 아는 값으로 서명해, 화면이 역할이나 고객 ID를 바꿔 쓰면 서명이 맞지 않아 거절된다.
 * 서버에 저장하지 않는다. APP_AUTH_SECRET 을 주지 않으면 켜질 때마다 새 값을 쓰므로, 서버가 다시 켜지면 입장권은 모두 무효가 된다.
 */
@Component
public class AccessTokens {

	public record Grant(Role role, String tenantId) {
	}

	private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
	private static final Base64.Decoder B64D = Base64.getUrlDecoder();

	private final byte[] secret;
	private final Clock clock;

	@org.springframework.beans.factory.annotation.Autowired
	public AccessTokens(@Value("${app.auth.secret:}") String secret) {
		this(secret, Clock.systemUTC());
	}

	AccessTokens(String secret, Clock clock) {
		if (secret == null || secret.isBlank()) {
			this.secret = new byte[32];
			new SecureRandom().nextBytes(this.secret);
		}
		else {
			this.secret = secret.getBytes(StandardCharsets.UTF_8);
		}
		this.clock = clock;
	}

	public String issue(Role role, String tenantId, Duration ttl) {
		String tenant = tenantId == null ? "" : tenantId;
		String body = role.name() + "|" + B64.encodeToString(tenant.getBytes(StandardCharsets.UTF_8)) + "|"
				+ clock.instant().plus(ttl).getEpochSecond();
		return B64.encodeToString(body.getBytes(StandardCharsets.UTF_8)) + "." + B64.encodeToString(sign(body));
	}

	/** 서명이 맞고 기한이 남은 입장권만 돌려준다. */
	public Optional<Grant> verify(String token) {
		try {
			int dot = token.indexOf('.');
			if (dot < 1) {
				return Optional.empty();
			}
			String body = new String(B64D.decode(token.substring(0, dot)), StandardCharsets.UTF_8);
			byte[] given = B64D.decode(token.substring(dot + 1));
			if (!MessageDigest.isEqual(given, sign(body))) {
				return Optional.empty();
			}
			String[] parts = body.split("\\|", -1);
			if (parts.length != 3 || Long.parseLong(parts[2]) < clock.instant().getEpochSecond()) {
				return Optional.empty();
			}
			String tenant = new String(B64D.decode(parts[1]), StandardCharsets.UTF_8);
			return Optional.of(new Grant(Role.valueOf(parts[0]), tenant.isEmpty() ? null : tenant));
		}
		catch (RuntimeException e) {
			return Optional.empty();
		}
	}

	private byte[] sign(String body) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret, "HmacSHA256"));
			return mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}
}
