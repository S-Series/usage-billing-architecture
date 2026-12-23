package dev.usagebilling.access;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 어느 주소를 누가 부를 수 있는지 적은 표. 표에 없는 주소는 운영자만 부를 수 있다.
 * 새 주소를 만들고 여기에 적지 않으면 잠긴 채로 시작한다.
 */
public final class AccessPolicy {

	public enum Need {
		/** 누구나. 읽기와 입장. */
		ANYONE,
		/** 방문자의 시연. 한 번에 한 방문자만, 횟수에 한도가 있다. */
		VISITOR_DEMO,
		/** 주소에 적힌 고객 본인, 또는 운영자. */
		CUSTOMER_OF,
		/** 체험 고객이나 운영자. 어느 고객의 것인지는 주소에 없어 처리하는 쪽이 확인한다. */
		ANY_CUSTOMER,
		/** 사용량 접수. 게이트웨이의 키가 있어야 한다. */
		INGEST,
		/** 운영자만. */
		OPERATOR
	}

	public record Rule(Need need, String tenantId) {
	}

	private record Entry(String method, Pattern path, Need need) {
	}

	private static Entry e(String method, String regex, Need need) {
		return new Entry(method, Pattern.compile(regex), need);
	}

	private static final String ID = "([^/]+)";

	private static final List<Entry> TABLE = List.of(
			// 읽기와 입장
			e("GET", "/v1/(ping|health)", Need.ANYONE), e("GET", "/v1/overview", Need.ANYONE),
			e("GET", "/v1/periods", Need.ANYONE), e("GET", "/v1/reconciliations", Need.ANYONE),
			e("GET", "/v1/auth/me", Need.ANYONE), e("GET", "/v1/demo/auto-reset", Need.ANYONE), e("POST", "/v1/auth/operator", Need.ANYONE),
			e("GET", "/v1/portal/tenants", Need.ANYONE), e("POST", "/v1/portal/enter", Need.ANYONE),
			// 방문자의 시연: 운영 시나리오와 첫 화면의 네 가지
			e("POST", "/v1/demo/operation/(start|pause|resume|stop)", Need.VISITOR_DEMO),
			e("POST", "/v1/demo/bulk", Need.VISITOR_DEMO), e("POST", "/v1/demo/answer-table", Need.VISITOR_DEMO),
			e("POST", "/v1/demo/worker/\\d+/(kill|start)", Need.VISITOR_DEMO),
			e("POST", "/v1/demo/drift", Need.VISITOR_DEMO), e("POST", "/v1/demo/drift/undo", Need.VISITOR_DEMO),
			e("POST", "/v1/reconciliations", Need.VISITOR_DEMO),
			// 체험 고객: 자기 것만
			e("GET", "/v1/portal/" + ID, Need.CUSTOMER_OF), e("GET", "/v1/tenants/" + ID + "/account", Need.CUSTOMER_OF),
			e("POST", "/v1/tenants/" + ID + "/checkout", Need.CUSTOMER_OF),
			e("GET", "/v1/invoices/" + ID + "/[^/]+(/settlement)?", Need.CUSTOMER_OF),
			e("POST", "/v1/payments/(confirm|fail)", Need.ANY_CUSTOMER),
			// 사용량 접수
			e("POST", "/v1/events", Need.INGEST));

	private AccessPolicy() {
	}

	public static Rule ruleFor(String method, String path) {
		for (Entry entry : TABLE) {
			if (!entry.method().equals(method)) {
				continue;
			}
			Matcher m = entry.path().matcher(path);
			if (m.matches()) {
				String tenant = entry.need() == Need.CUSTOMER_OF ? m.group(1) : null;
				return new Rule(entry.need(), tenant);
			}
		}
		return new Rule(Need.OPERATOR, null);
	}
}
