package dev.usagebilling.event;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 사용량 이벤트 1건. 과금과 감사에 필요한 값만 담는다 (docs/03-data-model.md 1장).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UsageEvent(
		@JsonProperty("schema_version") @NotBlank String schemaVersion,
		@JsonProperty("event_id") @NotBlank String eventId,
		@JsonProperty("tenant_id") @NotBlank String tenantId,
		@JsonProperty("model") @NotBlank String model,
		@JsonProperty("usage") @NotNull @Valid Usage usage,
		// 요청 시각. 단가를 정하는 기준 (C-26)
		@JsonProperty("started_at") @NotNull Instant startedAt,
		// 완료 시각. 청구할 달을 정하는 기준 (C-26)
		@JsonProperty("completed_at") @NotNull Instant completedAt,
		@JsonProperty("status") @NotNull Status status,
		@JsonProperty("ip_hash") String ipHash,
		// 서버 도착 시각. 수집 서버가 붙인다. 보낸 쪽이 넣은 값은 쓰지 않는다.
		@JsonProperty("ingested_at") Instant ingestedAt) {

	public record Usage(
			@JsonProperty("input_tokens") @PositiveOrZero long inputTokens,
			@JsonProperty("output_tokens") @PositiveOrZero long outputTokens) {
	}

	public enum Status {
		@JsonProperty("succeeded")
		SUCCEEDED,
		@JsonProperty("failed")
		FAILED;

		public String dbValue() {
			return name().toLowerCase();
		}
	}

	@AssertTrue(message = "completed_at must not be before started_at")
	@com.fasterxml.jackson.annotation.JsonIgnore
	public boolean isCompletedAfterStarted() {
		return startedAt == null || completedAt == null || !completedAt.isBefore(startedAt);
	}

	public UsageEvent withIngestedAt(Instant at) {
		return new UsageEvent(schemaVersion, eventId, tenantId, model, usage, startedAt, completedAt, status, ipHash,
				at);
	}
}
