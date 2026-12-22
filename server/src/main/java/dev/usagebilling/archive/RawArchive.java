package dev.usagebilling.archive;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 큐를 지나간 이벤트를 가공하지 않고 그대로 쌓아 두는 곳. 대사의 정답지로 쓴다.
 * 저장하는 곳은 바꿔 끼울 수 있다. 로컬에서는 폴더, 배포에서는 Object Storage.
 */
public interface RawArchive {

	/** 이 구역에서 다음에 보관할 위치. 아무것도 없으면 0. */
	long nextOffset(int partition);

	/**
	 * 한 구역에서 이어 읽은 이벤트들을 도착 날짜별로 나눠 덧붙인다.
	 * 다 쓴 뒤에야 다음 위치가 옮겨진다. 도중에 죽으면 같은 구간을 다시 쓰게 되고,
	 * 그래서 같은 이벤트가 두 번 들어 있을 수 있다. 읽는 쪽이 event_id로 한 번만 센다.
	 */
	void append(int partition, long firstOffset, long lastOffset, Map<LocalDate, List<String>> linesByDate);

	/** 보관된 날짜들. 이른 날짜부터. */
	List<LocalDate> dates();

	/** 그 날짜에 도착한 이벤트를 구역과 위치 순서로 한 줄씩 넘긴다. */
	void forEachLine(LocalDate date, Consumer<String> line);

	long sizeBytes();
}
