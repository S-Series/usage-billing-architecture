package dev.usagebilling;

import org.springframework.boot.SpringApplication;

public class TestUsageBillingApplication {

	public static void main(String[] args) {
		SpringApplication.from(UsageBillingApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
