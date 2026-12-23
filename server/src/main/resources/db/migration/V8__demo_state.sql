-- 시연 데이터가 손대진 상태인지. 자동 초기화가 "시연이 끝난 뒤 한 번"만 하도록, 서버가 꺼졌다 켜져도 남게 DB에 둔다.
CREATE TABLE demo_state (
    id             int PRIMARY KEY CHECK (id = 1),
    dirty          boolean NOT NULL DEFAULT false,
    last_change_at timestamptz,
    last_reset_at  timestamptz
);
INSERT INTO demo_state (id) VALUES (1);
