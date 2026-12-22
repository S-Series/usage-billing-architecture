-- 구역별로 반영한 건수와 중복으로 걸러 낸 건수를 책갈피와 같은 행에 둔다.
-- 책갈피와 같은 트랜잭션에서 올리므로 책갈피와 늘 맞는다.
ALTER TABLE queue_offsets
    ADD COLUMN applied_count   bigint NOT NULL DEFAULT 0,
    ADD COLUMN duplicate_count bigint NOT NULL DEFAULT 0;

-- 이미 처리한 구간을 채운다. 구역별로 나눌 근거는 없어서 전체 합이 맞도록 채운다:
-- 읽고 지나간 건수에서 기록된 event_id 수를 뺀 것이 중복이고, 가장 많이 읽은 구역에 몰아 적는다.
WITH totals AS (
    SELECT (SELECT coalesce(sum(next_offset), 0) FROM queue_offsets)
         - (SELECT count(*) FROM processed_events) AS duplicates
), biggest AS (
    SELECT topic, partition_no FROM queue_offsets ORDER BY next_offset DESC, topic, partition_no LIMIT 1
)
UPDATE queue_offsets q
   SET duplicate_count = CASE WHEN (q.topic, q.partition_no) = (SELECT topic, partition_no FROM biggest)
                              THEN least(q.next_offset, greatest(t.duplicates, 0)) ELSE 0 END,
       applied_count = q.next_offset
                     - CASE WHEN (q.topic, q.partition_no) = (SELECT topic, partition_no FROM biggest)
                            THEN least(q.next_offset, greatest(t.duplicates, 0)) ELSE 0 END
  FROM totals t;
