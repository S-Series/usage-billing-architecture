package dev.usagebilling.reconcile;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReconciliationController {

	private final ReconciliationService service;

	public ReconciliationController(ReconciliationService service) {
		this.service = service;
	}

	/** 날짜를 주면 그 날짜만, 주지 않으면 기록이 있는 모든 도착 날짜를 대사한다. */
	@PostMapping("/v1/reconciliations")
	public List<ReconciliationService.Result> run(@RequestBody(required = false) Map<String, String> body) {
		String date = body == null ? null : body.get("ingested_date");
		List<LocalDate> dates = date != null ? List.of(LocalDate.parse(date)) : service.dates();
		return dates.stream().map(service::run).toList();
	}

	@GetMapping("/v1/reconciliations")
	public List<ReconciliationService.Result> latest() {
		return service.latest(31);
	}
}
