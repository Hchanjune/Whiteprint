-- 인스턴스 번호(TSID 노드 번호의 하위 4비트) 임차 표. PostgreSQL.
-- 서비스마다 자기 DB 에 하나씩 둔다. 기본 설정(platform.identifier.lease.initialize-schema=true)이면
-- 부팅 때 없으면 자동으로 만들지만, 운영 계정에 DDL 권한이 없으면 이 파일을 직접 적용한다.
-- 행은 (서비스, 슬롯)마다 하나, 최대 16행이고 지우지 않는다 — 만료 시각이 재사용 순서를 정한다.
CREATE TABLE IF NOT EXISTS identifier_instance_lease (
    service_id  INTEGER      NOT NULL,
    instance_id INTEGER      NOT NULL,   -- 0..15
    owner       VARCHAR(64)  NOT NULL,   -- 프로세스마다 새로 만드는 토큰(소유 판정)
    holder      VARCHAR(255) NOT NULL,   -- 파드 이름/pid (진단용)
    acquired_at TIMESTAMPTZ  NOT NULL,
    renewed_at  TIMESTAMPTZ  NOT NULL,
    expires_at  TIMESTAMPTZ  NOT NULL,   -- 이 시각 + reuse-delay 가 지나야 다른 인스턴스가 가져간다
    PRIMARY KEY (service_id, instance_id)
);
