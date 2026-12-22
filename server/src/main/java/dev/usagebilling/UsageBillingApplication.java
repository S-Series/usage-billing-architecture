package dev.usagebilling;

import java.time.Clock;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.config.TopicBuilder;

@SpringBootApplication
@EnableConfigurationProperties(AppProperties.class)
public class UsageBillingApplication {

	public static void main(String[] args) {
		SpringApplication.run(UsageBillingApplication.class, args);
	}

	// 시각은 서버에서만 정한다 (C-01). 모든 날짜 경계는 UTC다 (C-34).
	@Bean
	Clock clock() {
		return Clock.systemUTC();
	}

	@Bean
	NewTopic usageEventsTopic(AppProperties props) {
		return TopicBuilder.name(props.topic()).partitions(props.topicPartitions()).replicas(1).build();
	}
}
