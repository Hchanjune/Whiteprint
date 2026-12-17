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
-- 끝나지 않은 행(PENDING·PROCESSING·FAILED)만 담는 부분 인덱스라 작다.
-- 이미 운영 중인 테이블에는: CREATE INDEX CONCURRENTLY IF NOT EXISTS ... (트랜잭션 밖에서)
CREATE INDEX idx_event_outbox_unfinished_key_order ON event_outbox(partition_key, event_id)
    WHERE status IN ('PENDING', 'PROCESSING', 'FAILED');
