# Event Publisher Configuration Guide (SpringBoot)

This is document for the event publisher adapter. It contains settings and example descriptions.

이 문서는 플랫폼의 이벤트 발행 인터페이스를 사용하기 위한 설정 규격과 설명예시를 포함하고 있습니다.

### application.yml
```yaml
adapter:
  event:
    publisher:
      infrastructure-implementation: kafka
      claim-timeout-millis: 300000
      publish-timeout-millis: 30000
      retry:
        max-attempts: 10
        backoff-millis: 30000
        backoff-multiplier: 2.0
        max-backoff-millis: 600000
      kafka:
        datasource:
          host: localhost
          port: 9092
        topic-policy:
          auto-create: true
          prefix: wp
          separator: .
          version: v1
          topics:
            "[user.created]":
              partitions: 3
              replication-factor: 1
              retention-millis: 604800000
              cleanup-policy: delete
            "[user.deleted]":
              partitions: 3
              replication-factor: 1
              retention-millis: 604800000
              cleanup-policy: delete
        producer:
          acks: all
          batch-size: 16384
          linger-millis: 5
          compression-type: lz4
          retries: 2147483647
```

### 발행 결과 확인 · 재시도

폴러는 아웃박스의 PENDING 을 잡아 내보내고, **전달이 확인된 뒤에만** `PUBLISHED` 로 표시한다
(외부 이벤트 = 브로커 ack, 내부 이벤트 = 리스너가 예외 없이 끝남). 확인되지 않으면 `FAILED` 다.

```
PENDING → PROCESSING ── 전달 확인 → PUBLISHED
              ↓ 전송 실패 · 기한 내 결과 없음 · 리스너 예외
            FAILED   (WARN 로그)
              ↓ 백오프 경과 → 재시도 스케줄러가 PENDING 복귀
            … 총 max-attempts 회 시도까지 반복 …
              ↓ 마지막 시도도 실패
            DEAD   (ERROR 로그 · 자동 재시도 끝 · 같은 키의 뒤 이벤트는 이 이벤트를 건너뛰고 나간다)
```

| 설정 | 기본 | 의미 |
|---|---|---|
| `publish-timeout-millis` | 30000 | 한 배치(최대 100건)의 전달 결과를 기다리는 최대 시간. 배치를 먼저 전부 내보낸 뒤 한 번만 기다린다. `claim-timeout-millis` 보다 충분히 짧게 둘 것 |
| `retry.max-attempts` | 10 | **총 시도 횟수**(첫 시도 포함). `1` 이면 재시도하지 않는다 |
| `retry.backoff-millis` | 30000 | 첫 실패 뒤 대기 |
| `retry.backoff-multiplier` | 2.0 | 실패할 때마다 대기에 곱하는 배수(1 이상) |
| `retry.max-backoff-millis` | 600000 | 대기 상한 |
| `claim-timeout-millis` | 300000 | 이 시간 넘게 PROCESSING 인 행은 잡은 인스턴스가 죽은 것으로 보고 PENDING 으로 되돌린다 |

- n 번째 시도가 실패한 뒤 대기 = `backoff-millis × backoff-multiplier^(n-1)`, 최대 `max-backoff-millis`.
  기본값이면 30초 → 1분 → 2분 → 4분 → 8분 → 이후 10분씩으로, 약 55분 동안 다시 시도한다.
  재시도 스케줄러는 30초 주기라 실제 시점은 대기 + 최대 30초다. 대기는 마지막 시도를 **잡은 시각**(`last_attempted_at`)부터 센다.
- 시도 횟수는 아웃박스의 `attempt_count`(잡을 때마다 +1)로 센다 — 인스턴스가 죽어 되돌려진 시도도 한 번으로 친다.
- **전달은 "적어도 한 번"이다.** `publish-timeout-millis` 가 Kafka 의 전송 제한 시간(`delivery.timeout.ms`, 기본 120초)보다
  짧으면 기다리기를 그만둔 뒤에 전송이 성공할 수 있고, 그러면 재시도가 같은 이벤트를 한 번 더 보낸다.
  받는 쪽 인박스가 eventId 로 걸러내므로 다시 처리되지는 않는다.
- **내부 이벤트(INTERNAL)도 같은 재시도 대상이다.** 리스너 하나가 예외를 내면 그 이벤트는 FAILED 가 되고,
  재시도 때 **모든 리스너가 다시 불린다.** 내부 이벤트 리스너는 같은 이벤트를 두 번 받아도 안전하게(멱등) 만들 것 —
  플랫폼은 리스너별 완료 여부를 기억하지 않는다. (`@Async` 등으로 다른 스레드에서 도는 리스너의 예외는 결과에 잡히지 않는다.)
- 재시도를 모두 쓴 행은 `DEAD` 로 끝나고 정리(purge) 대상도 아니다. 원인을 고친 뒤 직접 되돌린다
  (되돌린 이벤트는 같은 키의 뒤 이벤트보다 **늦게** 나간다 — 아래 "발행 순서" 참고):

```sql
-- 재시도 소진 확인
SELECT event_id, event_type, partition_key, attempt_count, last_attempted_at
FROM event_outbox WHERE status = 'DEAD' ORDER BY event_id;

-- 되돌리기 — 다음 폴(1초)이 다시 내보낸다
UPDATE event_outbox SET status = 'PENDING', attempt_count = 0
WHERE status = 'DEAD' AND event_id = :eventId;
```

### 발행 순서 (파티션 키별 · 멀티 인스턴스)

**같은 파티션 키(`PartitionedEvent.partitionKey()`)의 이벤트는 `event_id` 순서대로 발행된다** —
폴러 인스턴스가 여럿이어도, 앞 이벤트가 실패해 재시도 중이어도 같다. 서로 다른 키는 서로 기다리지 않는다.

- **규칙**: 같은 키에 `event_id` 가 더 작은 행이 아직 끝나지 않았으면(`PENDING`·`PROCESSING`·`FAILED`) 그 행은 잡지 않는다.
  한 키에서는 가장 앞선 행 하나만 잡히고, 그 행이 `PUBLISHED` 가 된 뒤에야 다음 행이 잡힌다.
  한 번의 폴은 잡을 것이 없을 때까지 배치를 이어서 돌리므로, 같은 키에 쌓인 이벤트도 1초 주기를 기다리지 않고 차례로 나간다.
- **실패한 이벤트는 자기 키를 막는다.** 앞 이벤트가 `FAILED`(재시도 대기)인 동안 같은 키의 뒤 이벤트는 기다린다 —
  기본 설정이면 최대 약 55분. 실패할 때마다 `partitionKey` 가 찍힌 WARN 로그가 남는다. 다른 키는 영향이 없다.
- **`DEAD` 는 막지 않는다.** 재시도를 모두 쓰면 그 이벤트 하나를 건너뛰고(ERROR 로그) 같은 키의 뒤 이벤트가 나간다 —
  한 이벤트 때문에 키가 영원히 멈추지 않게 하기 위해서다. 받는 쪽은 그 키에서 **이벤트 하나가 빠진 채** 뒤 이벤트를 받는다.
  `DEAD` 를 수동으로 되돌리면 그 이벤트는 순서와 무관하게 늦게 나간다.
  (예전 버전이 남긴 "재시도 소진 `FAILED`" 행은 재시도 스케줄러가 30초 안에 `DEAD` 로 바꾼다.)
- **잡은 인스턴스가 죽으면** 그 행은 `PROCESSING` 으로 남아 `claim-timeout-millis` 동안 자기 키를 막고,
  그 뒤 `PENDING` 으로 되돌아가 같은 키의 뒤 이벤트보다 먼저 다시 나간다.
- **키가 없는 이벤트**(`PartitionedEvent` 가 아닌 이벤트, `partition_key = 0`)는 순서를 보장하지 않는다 —
  예전처럼 한 배치에 여러 건이 함께 나가고, 실패한 이벤트가 다른 이벤트를 막지 않는다. 순서가 필요하면 키를 선언할 것.
  (`partitionKey()` 가 0 을 돌려주는 이벤트도 키가 없는 것으로 본다.)
- **순서의 기준은 `event_id`(TSID — 밀리초 시각 + 노드 번호 + 시퀀스)다.** 한 인스턴스 안에서는 만든 순서와 같다.
  서로 다른 인스턴스가 같은 키의 이벤트를 수 밀리초 안에(또는 시계가 어긋난 채) 만들면 `event_id` 순서가 실제 순서와 다를 수 있다.
  또 앞선 `event_id` 를 가진 트랜잭션이 **더 늦게 커밋**하면, 먼저 커밋된 뒤 이벤트가 먼저 나간다(폴러는 커밋 전 행을 볼 수 없다).
  같은 키의 이벤트를 만드는 트랜잭션끼리는 애그리거트 락·버전으로 직렬화되어 있어야 한다 — 보통의 애그리거트 저장이 이미 그렇다.
- **중복은 여전히 가능하다**("적어도 한 번"). 같은 이벤트가 두 번 나가도 처음 나간 순서는 지켜진다.
- **인덱스**: 순서 확인은 아래 부분 인덱스를 쓴다(`jpa/eventOutbox.sql` 에 포함). 없어도 동작은 같지만 PENDING 이 쌓였을 때 느려진다.
  운영 중인 테이블에는 `CONCURRENTLY` 로 추가한다.

```sql
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_event_outbox_unfinished_key_order
    ON event_outbox(partition_key, event_id)
    WHERE status IN ('PENDING', 'PROCESSING', 'FAILED');
```

- Kafka 로 나간 뒤의 순서는 파티션이 지킨다(메시지 키 = `partition_key`). 같은 키의 두 이벤트가 동시에 전송 중인 일이 없으므로
  프로듀서의 `max.in.flight`·내부 재시도 설정과 무관하게 순서가 유지된다.
- Mongo 스토어도 같은 규칙이다(문서 단위 원자적 claim — 두 인스턴스가 같은 문서를 함께 잡지 않는다).

### topic-policy.topics

발행을 허용할 이벤트 타입 목록이자 토픽 스펙. 토픽명은
`prefix{separator}{eventType}{separator}version` 규칙으로 만들어진다(위 예시 → `wp.user.created.v1`).

이 맵은 **화이트리스트로도 동작한다.** 여기에 없는 `eventType` 을 EXTERNAL 로 발행하면
`TOPIC_NOT_CONFIGURED` 가 나고 해당 outbox 행이 FAILED 로 마킹된다
(설정을 고치기 전까지는 재시도해도 같은 이유로 실패하고, `retry.max-attempts` 를 다 쓰면 DEAD 로 끝난다 —
그동안 같은 파티션 키의 뒤 이벤트는 기다린다).

`auto-create: true` 면 기동 시점에 AdminClient 로 선언된 토픽을 생성한다
(`datasource` 의 브로커 주소를 그대로 쓴다 — `spring.kafka.*` 설정은 보지 않는다).
이미 있는 토픽은 건너뛰고, **브로커에 접속하지 못해도 경고만 남기고 기동은 계속된다**
(접속 확인이 필요하면 `connection-validation.enabled: true`).

**빈 맵(`{}`)이어도 기동된다.** 토픽 생성도 하지 않는다 — 아직 외부로 발행할 이벤트가
없는 서비스를 위한 것이다.

### build.gradle.kts

```kotlin

implementation(project(":platform:adapter:event:publisher"))

```