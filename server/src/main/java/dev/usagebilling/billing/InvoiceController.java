package dev.usagebilling.billing;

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

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

@RestController
@ConditionalOnProperty(name = "app.role.billing", havingValue = "true", matchIfMissing = true)
public class InvoiceController {

	public record IssueRequest(@JsonProperty("tenant_id") @NotBlank String tenantId,
			@JsonProperty("period_id") @NotBlank @Pattern(regexp = "\\d{4}-\\d{2}") String periodId) {
	}

	private final InvoiceService invoices;

	public InvoiceController(InvoiceService invoices) {
		this.invoices = invoices;
	}

	@PostMapping("/v1/invoices")
	public InvoiceService.Invoice issue(@Valid @RequestBody IssueRequest request) {
		return invoices.issue(request.tenantId(), request.periodId());
	}

	@GetMapping("/v1/invoices/{tenantId}/{periodId}")
	public ResponseEntity<InvoiceService.Invoice> get(@PathVariable String tenantId, @PathVariable String periodId) {
		return ResponseEntity.of(invoices.find(tenantId, periodId));
	}

	@ExceptionHandler(InvoiceService.UnpricedUsageException.class)
	public ResponseEntity<Map<String, String>> unpriced(InvoiceService.UnpricedUsageException e) {
		return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
	}
}
