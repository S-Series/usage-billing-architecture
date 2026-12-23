package dev.usagebilling.access;

/** 요청을 보낸 쪽이 누구인지. 뒤로 갈수록 할 수 있는 일이 많다. */
public enum Role {
	/** 로그인하지 않은 방문자. 보기와 정해진 시연만 한다. */
	VISITOR,
	/** 체험 고객. 자기 고객 ID의 청구서와 결제만 다룬다. */
	CUSTOMER,
	/** 운영자. 초기화, 대량 전송, 마감, 번복을 포함해 모두 한다. */
	OPERATOR
}
