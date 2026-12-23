package dev.usagebilling.web;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 화면이 서버와 다른 주소에 있을 때, 어느 화면 주소의 요청을 받을지 정한다.
 * APP_ALLOWED_ORIGINS 가 비어 있으면 아무 것도 허용하지 않는다. 화면과 서버가 같은 주소(개발용 프록시)면 필요 없다.
 */
@Configuration
public class WebAccessConfig implements WebMvcConfigurer {

	private final List<String> allowedOrigins;

	public WebAccessConfig(@Value("${app.allowed-origins:}") String allowedOrigins) {
		this.allowedOrigins = Arrays.stream(allowedOrigins.split(","))
			.map(String::trim)
			.filter(s -> !s.isEmpty())
			.toList();
	}

	@Override
	public void addCorsMappings(CorsRegistry registry) {
		if (allowedOrigins.isEmpty()) {
			return;
		}
		registry.addMapping("/v1/**")
			.allowedOrigins(allowedOrigins.toArray(String[]::new))
			.allowedMethods("GET", "POST")
			.allowedHeaders("Content-Type", "Authorization", "X-Visitor", "X-Api-Key")
			.maxAge(3600);
	}

	/** 서버가 깨어 있는지 화면이 묻는 가벼운 주소. DB도 큐도 건드리지 않는다. */
	@RestController
	static class Ping {

		@GetMapping({ "/v1/ping", "/v1/health" })
		Map<String, Boolean> ping() {
			return Map.of("awake", true);
		}
	}
}
