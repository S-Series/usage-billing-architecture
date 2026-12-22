-- 시연용 완전 초기화가 큐를 비우는 대신, "여기서부터 다시 센다"는 위치를 구역마다 적어 둔다.
-- 큐에 남아 있는 예전 이벤트는 책갈피가 이미 지나간 것이라 다시 읽히지 않는다.
-- 화면의 접수 건수와 보관 건수는 이 위치 뒤의 것만 센다.
ALTER TABLE queue_offsets ADD COLUMN baseline_offset bigint NOT NULL DEFAULT 0;
