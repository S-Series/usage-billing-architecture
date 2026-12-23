package dev.usagebilling.payment;

import java.math.BigDecimal;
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

	public record ConfirmRequest(String orderId, String paymentKey, BigDecimal amount) {
	}

	public record FailRequest(String orderId, String code, String message) {
	}

	private final SettlementService settlements;

	public SettlementController(SettlementService settlements) {
		this.settlements = settlements;
	}

	/** 고객에게 받을 돈. 최소 결제 금액에 못 미치면 다음 달 청구서와 합쳐 받는다. */
	@GetMapping("/v1/tenants/{tenantId}/account")
	public SettlementService.Account account(@PathVariable String tenantId) {
		return settlements.account(tenantId);
	}

	/** 결제 시작. 받을 청구서를 모아 주문을 만들고, 화면이 결제창을 여는 데 필요한 것을 돌려준다. */
	@PostMapping("/v1/tenants/{tenantId}/checkout")
	public SettlementService.CheckoutResult checkout(@PathVariable String tenantId) {
		return settlements.checkout(tenantId);
	}

	/** 결제 확정. 결제창에서 돌아온 결제 번호, 주문 번호, 금액을 받아 금액을 대조한 뒤 결제 회사에 확정을 요청한다. */
	@PostMapping("/v1/payments/confirm")
	public SettlementService.Account confirm(@RequestBody ConfirmRequest request,
			jakarta.servlet.http.HttpServletRequest http) {
		requireOwnOrder(http, request.orderId());
		return settlements.confirm(request.orderId(), request.paymentKey(), request.amount());
	}

	/** 고객이 결제창에서 승인하지 않았을 때 화면이 알린다. */
	@PostMapping("/v1/payments/fail")
	public Map<String, Object> fail(@RequestBody FailRequest request, jakarta.servlet.http.HttpServletRequest http) {
		requireOwnOrder(http, request.orderId());
		String reason = (request.code() == null ? "" : request.code() + " ")
				+ (request.message() == null ? "" : request.message());
		settlements.fail(request.orderId(), reason.trim());
		return Map.of("orderId", String.valueOf(request.orderId()));
	}

	/** 받았는지 알 수 없어 사람이 봐야 하는 결제. */
	@GetMapping("/v1/payments/attention")
	public List<SettlementService.Payment> paymentsNeedingAttention() {
		return settlements.paymentsNeedingAttention();
	}

	@PostMapping("/v1/payments/{orderId}/retry")
	public SettlementService.Account retryPayment(@PathVariable String orderId) {
		return settlements.retryPaymentByOperator(orderId);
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

	/** 자동 재시도를 다 쓰고도 끝나지 않았거나 결제 회사가 거절해 사람이 봐야 하는 환불. */
	@GetMapping("/v1/refunds/attention")
	public List<SettlementService.Refund> attention() {
		return settlements.needingAttention();
	}

	@PostMapping("/v1/refunds/{refundId}/retry")
	public Map<String, Object> retry(@PathVariable long refundId) {
		settlements.retryByOperator(refundId);
		return Map.of("refundId", refundId);
	}

	/** 체험 고객은 자기 주문만 확정하거나 실패로 알릴 수 있다. 운영자는 모든 주문을 다룬다. */
	private void requireOwnOrder(jakarta.servlet.http.HttpServletRequest http, String orderId) {
		if (dev.usagebilling.access.Access.roleOf(http) == dev.usagebilling.access.Role.OPERATOR) {
			return;
		}
		String owner = settlements.ownerOfOrder(orderId);
		if (owner == null || !owner.equals(dev.usagebilling.access.Access.tenantOf(http))) {
			throw new NotYourOrder();
		}
	}

	static class NotYourOrder extends RuntimeException {
	}

	@ExceptionHandler(NotYourOrder.class)
	public ResponseEntity<Map<String, String>> notYourOrder(NotYourOrder e) {
		return ResponseEntity.status(org.springframework.http.HttpStatus.FORBIDDEN)
			.body(Map.of("error", "다른 고객의 주문입니다"));
	}

	@ExceptionHandler(SettlementService.Rejected.class)
	public ResponseEntity<Map<String, String>> rejected(SettlementService.Rejected e) {
		return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
	}
}
