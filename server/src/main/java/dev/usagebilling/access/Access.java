package dev.usagebilling.access;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import dev.usagebilling.demo.LiveOperation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 모든 요청이 지나는 문. 요청마다 누구인지 정하고, {@link AccessPolicy}의 표에 따라 받아들이거나 거절한다.
 * APP_AUTH_MODE=open 이면 모두 운영자로 본다. 개발용 PC에서만 쓴다. 주지 않으면 잠긴 상태(locked)다.
 */
@Component
public class Access implements HandlerInterceptor, WebMvcConfigurer {

	public static final String ROLE = "access.role";
	public static final String TENANT = "access.tenant";

	private static final String COUNTED = "access.counted";

	@org.springframework.beans.factory.annotation.Autowired
	@org.springframework.context.annotation.Lazy
	private dev.usagebilling.idle.IdleRest idle;

	@org.springframework.beans.factory.annotation.Autowired
	private ObjectProvider<dev.usagebilling.demo.AutoReset> autoReset;

	private final boolean open;
	private final AccessTokens tokens;
	private final byte[] ingestKeyHash;
	private final VisitorGate visitors;

	public Access(@Value("${app.auth.mode:locked}") String mode, @Value("${app.auth.ingest-key:}") String ingestKey,
			AccessTokens tokens, ObjectProvider<LiveOperation> live) {
		this.open = "open".equalsIgnoreCase(mode.trim());
		this.tokens = tokens;
		this.ingestKeyHash = ingestKey.isBlank() ? null : sha256(ingestKey);
		this.visitors = new VisitorGate(Clock.systemUTC(), () -> {
			LiveOperation operation = live.getIfAvailable();
			return operation != null && operation.isActive();
		});
	}

	public boolean open() {
		return open;
	}

	public VisitorGate visitors() {
		return visitors;
	}

	public static Role roleOf(HttpServletRequest request) {
		Object role = request.getAttribute(ROLE);
		return role instanceof Role r ? r : Role.VISITOR;
	}

	public static String tenantOf(HttpServletRequest request) {
		return (String) request.getAttribute(TENANT);
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(this).addPathPatterns("/v1/**");
	}

	@Override
	public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
			Exception ex) {
		if (request.getAttribute(COUNTED) != null) {
			idle.requestFinished();
		}
		// 데이터를 바꾸는 동작이 성공했으면 자동 초기화의 시간을 다시 센다.
		String uri = request.getRequestURI();
		if ("POST".equals(request.getMethod()) && response.getStatus() < 400 && !uri.startsWith("/v1/auth/")
				&& !uri.equals("/v1/portal/enter") && !uri.equals("/v1/demo/reset")) {
			autoReset.ifAvailable(dev.usagebilling.demo.AutoReset::touched);
		}
	}

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
			throws IOException {
		if ("OPTIONS".equals(request.getMethod())) {
			return true;
		}
		// 상태 확인용 주소만 빼고, 모든 요청은 "쓰는 중"으로 센다. 쉬고 있었으면 여기서 깨어난다.
		if (!"/v1/health".equals(request.getRequestURI())) {
			request.setAttribute(COUNTED, true);
			idle.requestStarted();
		}
		Role role = Role.VISITOR;
		String tenant = null;
		if (open) {
			role = Role.OPERATOR;
		}
		else {
			String header = request.getHeader("Authorization");
			if (header != null && header.startsWith("Bearer ")) {
				Optional<AccessTokens.Grant> grant = tokens.verify(header.substring(7).trim());
				if (grant.isEmpty()) {
					return refuse(response, HttpStatus.UNAUTHORIZED, "입장권이 맞지 않거나 기한이 지났습니다. 다시 들어와 주세요");
				}
				role = grant.get().role();
				tenant = grant.get().tenantId();
			}
		}
		request.setAttribute(ROLE, role);
		request.setAttribute(TENANT, tenant);
		if (role == Role.OPERATOR) {
			return true;
		}
		AccessPolicy.Rule rule = AccessPolicy.ruleFor(request.getMethod(), request.getRequestURI());
		switch (rule.need()) {
			case ANYONE:
				return true;
			case VISITOR_DEMO: {
				String reason = visitors.tryAct(request.getHeader("X-Visitor"),
						request.getRequestURI().endsWith("/operation/start"));
				return reason == null || refuse(response, HttpStatus.TOO_MANY_REQUESTS, reason);
			}
			case CUSTOMER_OF:
				if (role == Role.CUSTOMER && rule.tenantId().equals(tenant)) {
					return true;
				}
				return refuse(response, role == Role.CUSTOMER ? HttpStatus.FORBIDDEN : HttpStatus.UNAUTHORIZED,
						role == Role.CUSTOMER ? "다른 고객의 정보는 볼 수 없습니다" : "이 고객으로 입장한 뒤에 볼 수 있습니다");
			case ANY_CUSTOMER:
				return role == Role.CUSTOMER || refuse(response, HttpStatus.UNAUTHORIZED, "고객으로 입장한 뒤에 할 수 있습니다");
			case INGEST: {
				String key = request.getHeader("X-Api-Key");
				boolean ok = ingestKeyHash != null && key != null && MessageDigest.isEqual(ingestKeyHash, sha256(key));
				return ok || refuse(response, HttpStatus.UNAUTHORIZED, "사용량을 보낼 수 있는 키가 아닙니다");
			}
			default:
				return refuse(response, HttpStatus.FORBIDDEN, "운영자만 할 수 있습니다");
		}
	}

	private static boolean refuse(HttpServletResponse response, HttpStatus status, String message) throws IOException {
		response.setStatus(status.value());
		response.setContentType("application/json;charset=UTF-8");
		response.getWriter().write("{\"error\":\"" + message + "\"}");
		return false;
	}

	private static byte[] sha256(String value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/** 입장과 운영자 확인. */
	@RestController
	static class Doors {

		private static final Duration OPERATOR_TTL = Duration.ofHours(8);
		private static final Duration CUSTOMER_TTL = Duration.ofHours(2);

		record PasswordRequest(String password) {
		}

		record EnterRequest(String tenantId) {
		}

		private final Access access;
		private final AccessTokens tokens;
		private final OperatorLogin login;
		private final JdbcClient jdbc;

		Doors(Access access, AccessTokens tokens, OperatorLogin login, JdbcClient jdbc) {
			this.access = access;
			this.tokens = tokens;
			this.login = login;
			this.jdbc = jdbc;
		}

		/** 화면이 지금 누구로 보이는지 묻는다. 버튼을 보일지 정하는 데만 쓰고, 막는 일은 서버가 한다. */
		@GetMapping("/v1/auth/me")
		Map<String, Object> me(HttpServletRequest request) {
			String tenant = tenantOf(request);
			return Map.of("open", access.open(), "role", roleOf(request).name(), "tenantId", tenant == null ? "" : tenant,
					"operatorLogin", login.configured(), "visitorBulkLimit", VisitorGate.BULK_PER_CALL);
		}

		@PostMapping("/v1/auth/operator")
		ResponseEntity<Map<String, Object>> operator(@RequestBody PasswordRequest request) {
			return switch (login.check(request.password())) {
				case OK -> ResponseEntity.ok(Map.of("token", tokens.issue(Role.OPERATOR, null, OPERATOR_TTL)));
				case LOCKED -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
					.body(Map.of("error", "여러 번 틀려 잠시 막았습니다. " + login.lockedSeconds() + "초 뒤 다시 해 주세요"));
				case NOT_CONFIGURED -> ResponseEntity.status(HttpStatus.FORBIDDEN)
					.body(Map.of("error", "이 서버에는 운영자 비밀번호가 설정되어 있지 않습니다"));
				case WRONG -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "비밀번호가 맞지 않습니다"));
			};
		}

		/** 체험 고객으로 입장. 진짜 로그인이 아니라, 고른 고객 한 명의 것만 볼 수 있는 입장권을 준다. */
		@PostMapping("/v1/portal/enter")
		ResponseEntity<Map<String, Object>> enter(@RequestBody EnterRequest request) {
			boolean exists = request.tenantId() != null
					&& jdbc.sql("SELECT count(*) FROM tenants WHERE tenant_id = :t")
						.param("t", request.tenantId())
						.query(Long.class)
						.single() == 1;
			if (!exists) {
				return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "없는 고객입니다"));
			}
			return ResponseEntity.ok(Map.of("tenantId", request.tenantId(), "token",
					tokens.issue(Role.CUSTOMER, request.tenantId(), CUSTOMER_TTL)));
		}
	}
}
