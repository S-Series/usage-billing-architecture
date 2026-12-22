package dev.usagebilling.payment;

import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonProperty;

@RestController
@ConditionalOnProperty(name = "app.role.billing", havingValue = "true", matchIfMissing = true)
public class SettlementController {

	public record ReverseRequest(@JsonProperty("event_id") String eventId, String reason) {
	}

	private final SettlementService settlements;

	public SettlementController(SettlementService settlements) {
		this.settlements = settlements;
	}

	@PostMapping("/v1/invoices/{tenantId}/{periodId}/pay")
	public SettlementService.Settlement pay(@PathVariable String tenantId, @PathVariable String periodId) {
		return settlements.pay(tenantId, periodId);
	}

	@GetMapping("/v1/invoices/{tenantId}/{periodId}/settlement")
	public SettlementService.Settlement settlement(@PathVariable String tenantId, @PathVariable String periodId) {
		return settlements.settlement(tenantId, periodId);
	}

	/** 초과 청구 번복. 이미 결제된 청구서라면 더 받은 만큼을 곧바로 환불한다. */
	@PostMapping("/v1/reversals")
	public SettlementService.Settlement reverse(@RequestBody ReverseRequest request) {
		return settlements.reverse(request.eventId(), request.reason());
	}

	/** 자동 재시도를 다 쓰고도 끝나지 않아 사람이 봐야 하는 환불. */
	@GetMapping("/v1/refunds/attention")
	public List<SettlementService.Refund> attention() {
		return settlements.needingAttention();
	}

	@PostMapping("/v1/refunds/{refundId}/retry")
	public Map<String, Object> retry(@PathVariable long refundId) {
		settlements.retryByOperator(refundId);
		return Map.of("refundId", refundId);
	}

	@ExceptionHandler(SettlementService.Rejected.class)
	public ResponseEntity<Map<String, String>> rejected(SettlementService.Rejected e) {
		return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
	}
}
