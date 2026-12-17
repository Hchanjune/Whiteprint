CREATE TABLE event_outbox (
    event_id BIGINT PRIMARY KEY,
    trace_id VARCHAR(64),
    causation_id VARCHAR(64),
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    issuer VARCHAR(100),
    producer VARCHAR(100),
    schema_version VARCHAR(20) NOT NULL,
    partition_key BIGINT NOT NULL,
    event_scope VARCHAR(20) NOT NULL,
    event_type VARCHAR(200) NOT NULL,
    payload BYTEA NOT NULL,
    payload_json TEXT NOT NULL,
    metadata_json TEXT NOT NULL,
    status VARCHAR(20) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    last_attempted_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX idx_event_outbox_status_occurred_at ON event_outbox(status, occurred_at);

-- 파티션 키별 발행 순서 — claim 이 "같은 키에 더 앞선(event_id 가 작은) 끝나지 않은 행이 있는가"를 이 인덱스로 확인한다.
-- 끝나지 않은 행(PENDING·PROCESSING·FAILED)만 담는 부분 인덱스라 작다. 없어도 결과는 같고, PENDING 이 쌓였을 때 claim 만 느려진다.
-- 이미 운영 중인 테이블에는 아래를 트랜잭션 밖에서 실행한다(CONCURRENTLY 는 psql --single-transaction·BEGIN 블록 안에서 못 돈다):
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_event_outbox_unfinished_key_order
--       ON event_outbox(partition_key, event_id)
--       WHERE status IN ('PENDING', 'PROCESSING', 'FAILED');
-- status 는 PENDING·PROCESSING·PUBLISHED·FAILED·DEAD(재시도 소진 — 키를 막지 않음). VARCHAR(20) 이라 칸 변경은 없다.
-- 재시도 소진 행을 찾는 운영 쿼리는 status = 'DEAD' 로. 규칙 전체는 adapter/event/publisher/configuration.md "발행 순서".
CREATE INDEX idx_event_outbox_unfinished_key_order ON event_outbox(partition_key, event_id)
    WHERE status IN ('PENDING', 'PROCESSING', 'FAILED');
