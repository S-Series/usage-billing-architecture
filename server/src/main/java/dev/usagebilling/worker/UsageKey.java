package dev.usagebilling.worker;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 사전 집계 행의 키. 같은 키의 사용량은 한 행에 더한다.
 */
record UsageKey(String tenantId, String model, String metricType, String status, Instant startedHour,
		String periodId, String billingPeriodId, LocalDate ingestedDate) {
}
