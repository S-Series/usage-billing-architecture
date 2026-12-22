package dev.usagebilling.billing;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "app.role.billing", havingValue = "true", matchIfMissing = true)
public class InvoiceController {

	private final InvoiceService invoices;

	private final PeriodService periods;

	public InvoiceController(InvoiceService invoices, PeriodService periods) {
		this.invoices = invoices;
		this.periods = periods;
	}

	@GetMapping("/v1/periods")
	public List<PeriodService.Period> periods() {
		return periods.list();
	}

	/** 월 마감. 조건에 걸리면 409와 이유를 돌려주고 아무것도 바꾸지 않는다. 청구서는 여기서만 만들어진다. */
	@PostMapping("/v1/periods/{periodId}/close")
	public ResponseEntity<PeriodService.CloseResult> close(@PathVariable String periodId) {
		PeriodService.CloseResult result = periods.close(periodId);
		return ResponseEntity.status(result.closed() ? HttpStatus.OK : HttpStatus.CONFLICT).body(result);
	}

	@GetMapping("/v1/invoices/{tenantId}/{periodId}")
	public ResponseEntity<InvoiceService.Invoice> get(@PathVariable String tenantId, @PathVariable String periodId) {
		return ResponseEntity.of(invoices.find(tenantId, periodId));
	}
}
