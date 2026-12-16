# Inbox 처리 모드 사용 가이드 (PARTITION_ORDERED / 재시도 / 하트비트)

핸들러 관점의 실용 가이드. 설계 배경·근거는 [partition-ordered-design.md](./partition-ordered-design.md) 참고.

## 1. 처리 모드 선택

| 모드 | 보장 | 언제 쓰나 |
|---|---|---|
| `SERIAL` (기본) | **인스턴스 안에서만** 1건씩. 복제본이 여럿이면 인스턴스끼리 병렬 — 순서·전체 직렬 무보장 | 하위호환 기본값일 뿐. 새로 쓰지 말 것(= PARALLEL + `workerPoolSize=1`) |
| `PARALLEL` | 경쟁 소비 병렬(인스턴스당 `workerPoolSize` 건). 순서 무보장 | 순서 무관 + 멱등 핸들러 (버전 조건 upsert 프로젝션, 다시 계산하는 집계, 유니크로 막히는 생성, 알림 등) |
| `PARTITION_ORDERED` | **같은 partition_key 는 전 인스턴스 통틀어 1건씩, 다른 키는 병렬.** 순서(event_id)는 **같은 이벤트 타입 안에서만**, FAILED/DEAD 의 키 블로킹은 **타입 무관** | 같은 키를 하나씩 처리하고 앞선 실패 시 뒤를 멈춰야 하는 인과 사슬 (부모→자식 의존 프로젝션, 상태머신, 긴 처리) |

**멀티 인스턴스(k8s 무상태 복제본) 기준 선택**: 순서 무관·멱등이면 `PARALLEL`, 아니면 `PARTITION_ORDERED`.
`SERIAL` 은 복제본이 1대이고 실패가 없을 때만 대략 순서대로 보일 뿐이라 정합성 수단이 아니다.
`PARTITION_ORDERED` 를 쓸 핸들러는 **먼저 멱등으로** 만든다 — 재처리 실패로 DEAD 가 나면 그 키가 영구 정지한다.

## 2. 빠른 시작 (PARTITION_ORDERED)

### 핸들러 opt-in

```kotlin
@Component
class MyEventHandler(
    private val useCase: MyUseCase,
): AbstractEventHandler<MyEvent>() {
    override val eventType: String = "my.event.type"
    override val eventClass: KClass<MyEvent> = MyEvent::class
    override val processingMode: ProcessingMode = ProcessingMode.PARTITION_ORDERED
    // override val workerPoolSize: Int = 10          // 필요 시 조정
    // override val maxAttempts: Int = 3              // 필요 시 조정
    // override val retryBackoffBaseMillis: Long = 30_000

    @ManagedEventHandler
    override fun handle(event: MyEvent) { useCase.handle(event.toCommand()) }
}
```

### 적용 전 체크리스트

- [ ] **이벤트가 `PartitionedEvent` 를 구현하고 의미 있는 키를 반환하는가?**
  ```kotlin
  data class MyEvent(...): AbstractTraceableEvent(), IntegrationEvent, PartitionedEvent {
      override fun partitionKey(): Long = aggregateId   // 순서 보장의 단위
  }
  ```
  ⚠️ **미구현 시 partitionKey = 0L 로 폴백** → 그 타입의 **모든 이벤트가 한 키로 묶여
  전역 직렬화**된다(병렬성 소멸). PARTITION_ORDERED 를 켜기 전 반드시 확인.
- [ ] **인덱스 DDL** (JPA/Postgres — 각 서비스 IObox.sql 에 포함, 기존 DB엔 수동 실행):
  ```sql
  CREATE INDEX idx_event_inbox_partition_key_status ON event_inbox(partition_key, status);
  CREATE INDEX idx_event_inbox_event_type_status ON event_inbox(event_type, status);
  ```
  (Mongo 는 claim-lock 컬렉션·TTL 인덱스를 스토어가 런타임에 자동 보장 — DDL 불필요)
- [ ] **커넥션 풀 상향** — 처리 건마다 커넥션을 점유하므로 Hikari `maximum-pool-size` ≥
  `workerPoolSize + 여유` (기본 10+10 → **20 권장**).
- [ ] 멀티 인스턴스 기동 시: 같은 Kafka 컨슈머 그룹, `server.port` 만 분리.
  리밸런싱·인스턴스 고정 없음 — 새 인스턴스는 그냥 claim 경쟁에 합류한다.

## 3. 설정 레퍼런스

### 코드 (핸들러별 override)

| 프로퍼티 | 기본 | 의미 |
|---|---|---|
| `processingMode` | `SERIAL` | 처리 모드 |
| `workerPoolSize` | 10 | 인스턴스당 동시 처리(in-flight) 상한. 가상 스레드 + 슬롯 세마포어 |
| `maxAttempts` | 3 | **총 실행 횟수**(최초 1 + 재시도 2). 소진 시 DEAD. 크래시 후 재claim 도 카운트됨 |
| `retryBackoffBaseMillis` | 30,000 | n회차 실패 후 대기 = base × 2^(n-1) → 30s, 60s |

### yaml (서비스 전역)

```yaml
adapter:
  event:
    subscriber:
      # 하트비트 두절 임계 — "이 시간 이상 하트비트 없는 PROCESSING = 처리 주체 사망" 판정.
      # 처리 시간과 무관(살아있는 처리는 30초마다 갱신). 하트비트 주기의 3~4배 권장.
      stale-timeout-millis: 120000
```

## 4. 실패 · 재시도 · DEAD 라이프사이클

```
RECEIVED → PROCESSING ── 성공 → COMPLETED
               ↓ 예외
             FAILED   (키 블로킹 · WARN 로그 · 알림 없음)
               ↓ backoff 경과 → 재시도 스케줄러가 RECEIVED 복귀
             … 총 maxAttempts 회 실행까지 반복 …
               ↓ 마지막 실행도 실패
             DEAD     (키 블로킹 유지 · ERROR 로그 · 🔔 알림)
               ↓ 운영자가 재처리 요청(§6 DEAD 재처리)
             RECEIVED · attempt_count=0
```

| 실행 회차 | 실패 시 | 다음 재시도까지 |
|---|---|---|
| 1 | FAILED | 30초 |
| 2 | FAILED | 60초 |
| 3 (=maxAttempts) | **DEAD** | — (운영자 재처리) |

- PARTITION_ORDERED 에서 FAILED/DEAD 는 **해당 키의 후속 이벤트를 전부 정지**시킨다
  (순서 보장 — 실패 이벤트를 건너뛰지 않음). 다른 키는 영향 없음.
- 재시도 스케줄러는 30초 주기로 돌므로 실제 재시도 시점은 backoff + 최대 30초.

## 5. DEAD 알림 연동

**서비스 전역 (권장)** — 빈 하나 등록하면 그 서비스의 **모든 핸들러**에 적용:

```kotlin
@Configuration
class InboxAlertConfiguration {
    @Bean
    fun deadEventNotifier(slackClient: SlackClient): DeadEventNotifier =
        DeadEventNotifier { record, exception ->
            slackClient.send(
                "🔥 Inbox DEAD — type=${record.eventType}, eventId=${record.eventId}, " +
                "key=${record.partitionKey}: ${exception.message}\n" +
                "해당 키는 복구 전까지 블로킹됩니다."
            )
        }
}
```

**핸들러 개별** — 특정 핸들러만의 추가 동작(보상 로직 등):

```kotlin
override fun onEventDead(record: EventInbox, exception: Exception) {
    // 이 핸들러 타입에만 필요한 후처리
}
```

둘은 함께 동작한다(노티파이어 → 훅 순). 양쪽 모두 예외는 삼켜져 본 흐름을 깨지 않는다.

## 6. 운영

### 모니터링 쿼리

```sql
-- 재시도 대기 중 (자동 복구 예정 — 관찰만)
SELECT event_id, event_type, partition_key, attempt_count, last_attempted_at, error_message
FROM event_inbox WHERE status = 'FAILED' ORDER BY last_attempted_at;

-- 종결 실패 (키 블로킹 중 — 운영 대응 필요)
SELECT event_id, event_type, partition_key, attempt_count, error_message
FROM event_inbox WHERE status = 'DEAD' ORDER BY last_attempted_at;

-- 특정 키의 대기 백로그 (블로킹 영향 범위 확인)
SELECT event_id, event_type, status FROM event_inbox
WHERE partition_key = :key ORDER BY event_id;
```

### DEAD 재처리

원인을 수정한 뒤 `EventInboxReprocessor` 빈으로 되돌린다(인박스 자동 구성이 등록한다):

```kotlin
interface EventInboxReprocessor {
    fun reprocess(eventId: Long, includeFailed: Boolean = false): Boolean
    fun reprocessAll(eventType: String, from: Instant, to: Instant, includeFailed: Boolean = false): Int
}
```

- 되돌린 행은 `RECEIVED` · `attempt_count = 0` 이 된다 — 0.5초 내 폴러가 집어 가고, 재시도 횟수를 처음부터 다시 쓴다.
  PARTITION_ORDERED 면 그 키의 순서를 유지한 채 재개된다.
- `error_message` 는 지우지 않는다(마지막 실패 기록). 다음 실패가 덮어쓴다.
- 대상은 기본 **DEAD 만**. `includeFailed = true` 면 재시도 대기 중인 FAILED 도 백오프를 기다리지 않고 되돌린다.
  `RECEIVED` · `PROCESSING` · `COMPLETED` 는 어떤 경우에도 건드리지 않는다(완료된 이벤트는 다시 돌지 않는다).
- 일괄(`reprocessAll`)의 기간은 **마지막 실패 시각**(`last_attempted_at`) 기준 `from` 이상 `to` 미만이다 —
  "장애가 난 14:00~15:00 에 DEAD 가 된 `user.created` 전부" 같은 요청에 쓴다.
- 호출마다 INFO 로그(대상·되돌린 건수)가 남는다.
- **플랫폼은 빈만 제공한다.** 운영자가 부를 엔드포인트와 권한 검사는 서비스가 만든다:

```kotlin
@RestController
@RequestMapping("/admin/inbox")
class InboxAdminController(private val reprocessor: EventInboxReprocessor) {

    @PostMapping("/{eventId}/reprocess")   // 권한 검사는 서비스의 어드민 규칙대로
    fun reprocess(@PathVariable eventId: Long): Map<String, Boolean> =
        mapOf("requeued" to reprocessor.reprocess(eventId))
}
```

- 이벤트를 **포기하고 키만 풀고 싶으면**(순서 위반을 의식적으로 수용) 해당 행을
  DELETE 하거나 COMPLETED 로 마킹 — 이 결정은 자동화하지 않고 항상 사람이 한다.

### 중복 수신

인박스는 같은 eventId 를 **없을 때만** 기록한다. Kafka 가 같은 메시지를 다시 전달하거나(리밸런스, 오프셋 커밋 전 재시작)
발행 쪽이 재시도로 한 번 더 보내도, 이미 있는 행은 상태·시도 횟수·오류 기록이 그대로 유지되고 다시 처리되지 않는다.
두 소비자가 동시에 같은 이벤트를 넣어도 한쪽만 들어간다. 중복 수신은 정상 상황이라 DEBUG 로그만 남는다.

### 하트비트 / stale 동작 요약

- 처리 중인 이벤트는 30초마다 `last_attempted_at` 갱신(인스턴스당 전용 데몬 스레드).
- stale 스캐너(60초 주기)는 "하트비트 120초 두절 + PROCESSING"만 RECEIVED 로 회수.
- → **처리 시간이 아무리 길어도 살아있는 처리는 회수되지 않고**, 인스턴스 사망 시
  약 2.5~3분 내 다른 인스턴스가 이어받는다(재처리 안전성은 핸들러 멱등성 담당).

## 6-1. 정리(purge) — outbox · inbox

완료된 행은 자동으로 지워지지 않는다(브로커는 retention 이 있지만 DB 테이블은 영구 누적). 서비스가 켜면 하루 한 번 배치로 지운다.

```yaml
adapter:
  event:
    outbox:
      infrastructure-implementation: jpa
      purge:
        enabled: true            # 기본 false(하위호환)
        retention: 7d            # PUBLISHED 중 occurred_at 이 이만큼 지난 행
        cron: "0 0 4 * * *"
        zone: Asia/Seoul         # 기본 UTC
        batch-size: 1000         # 한 번에 지우는 최대 행 — 꽉 차면 빌 때까지 반복
        max-batches-per-run: 100 # 한 실행의 반복 상한, 남은 건 다음 실행
    inbox:
      infrastructure-implementation: jpa
      purge:
        enabled: true
        retention: 14d           # COMPLETED 중 processed_at 이 이만큼 지난 행
        cron: "0 10 4 * * *"
        zone: Asia/Seoul
```

| 대상 | 지우는 것 | 남기는 것 |
|---|---|---|
| outbox | `PUBLISHED` | `PENDING` · `PROCESSING` · `FAILED`(재시도 대기 또는 재시도 소진 — 조사 근거) |
| inbox | `COMPLETED` | `RECEIVED` · `PROCESSING` · `FAILED` · `DEAD`(재처리 대상) |

- ⚠ **inbox retention 은 브로커 보관 기간(Kafka retention)보다 길게.** 인박스 행은 eventId 중복 수신 차단에도 쓰인다 — 먼저 지우면 브로커가 재전달한 옛 이벤트를 새 것으로 받아 다시 처리한다. 기본 14일 = Kafka 기본 7일의 2배.
- retention 최소 1일, batch-size·max-batches-per-run 양수 — 어기면 기동 실패.
- 배치마다 트랜잭션이 따로라 큰 락·WAL 을 만들지 않는다. 여러 인스턴스가 동시에 돌아도 삭제라 결과가 같다(분산 락 불필요).
- 인덱스: JPA outbox `(status, occurred_at)`(기본 템플릿에 있음), JPA inbox `(status, processed_at)` = `idx_event_inbox_status_processed_at`(템플릿 `jpa/eventInbox.sql`). Mongo 는 문서 클래스에 같은 이름으로 선언돼 auto-index 로 생성 — **이름을 바꾸지 말 것**(운영 DB 에 선적용한 인덱스와 이름이 다르면 auto-index 가 충돌한다).
- 처음 켜면 그동안 쌓인 행을 한꺼번에 지우게 된다 — 배치 반복이 흡수하지만, 아주 크면 몇 번의 실행에 걸쳐 나뉜다.

## 7. 함정 모음

| 함정 | 증상 | 예방 |
|---|---|---|
| `PartitionedEvent` 미구현 | 전 이벤트 key=0 → 전역 직렬화(병렬성 소멸) | opt-in 전 partitionKey 확인 |
| 인덱스 미적용 | frontier/게이트 쿼리 풀스캔 | IObox.sql 인덱스 2개 실행 |
| 커넥션 풀 = 워커풀 | 커넥션 기근으로 처리 지연 | Hikari ≥ workerPoolSize + 여유 |
| SERIAL 인데 순서 기대 | SERIAL 은 순서 보장 안 함 — 복제본이 여럿이면 인스턴스끼리 병렬, 실패 건은 backoff 뒤 재시도라 단일 인스턴스에서도 뒤집힘 | 순서 필요하면 PARTITION_ORDERED |
| PARTITION_ORDERED 로 타입 간 순서 기대 | 같은 키라도 **다른 eventType 끼리는 순서 무보장**(동시에만 안 돎) | 타입 간 순서가 필요하면 이벤트에 시각·버전을 실어 처리 쪽에서 비교 |
| DEAD 를 SQL 로 직접 되돌리며 attempt_count 미리셋 | 복구 후 첫 실패에 즉시 재-DEAD | `EventInboxReprocessor` 로 되돌린다(시도 횟수를 0 으로 맞춘다) |
| 게이트는 키 전역 | 같은 key 면 **다른 eventType 이라도** 동시 처리 안 됨 | 의도된 동작(fail-safe) — 인과체인이면 영향 없음 |
