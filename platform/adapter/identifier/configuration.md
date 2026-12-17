# Identifier Configuration Guide (SpringBoot)

This is document for the identifier adapter. It contains settings and example descriptions.

이 문서는 식별자(TSID) 노드 번호 설정 규격과 설명예시를 포함하고 있습니다.

### 의존성

`adapter-web-servlet` / `adapter-web-reactive` 가 이 모듈을 가져오므로 **따로 추가하지 않아도 됩니다.**
web 어댑터가 이미 응답 id 생성에 TSID 를 쓰기 때문에 의존이 인위적이지 않고,
소비처가 추가를 잊어 조용히 노드 0 으로 도는 일을 막기 위해서이기도 합니다.

web 없는 애플리케이션(순수 배치·워커 등)은 `adapter-identifier` 를 직접 추가해야 노드 번호가 배선됩니다.
추가하지 않으면 기동은 되지만 **노드 0 으로 돌아 다른 서비스와 id 가 겹칠 수 있습니다.**

### application.yml
```yaml
platform:
  identifier:
    service-id: 7      # 필수. 서비스마다 고유한 번호 (0..63)
    # instance-id: 0   # 선택 (0..15). 주면 그 값으로 고정하고 임차하지 않는다(로컬·테스트용). 평소에는 두지 않는다.
    required: true     # 기본값. false 면 service-id 미설정을 허용한다(전환기용)
    lease:             # 인스턴스 번호 임차 — 전부 선택이고 아래가 기본값이다
      enabled: true              # false 면 임차 없이 인스턴스 0
      required: false            # true 면 임차할 저장소가 없을 때 기동 실패(운영 권장)
      store: auto                # auto | jdbc | mongo | redis
      ttl: 60s                   # 갱신 없이 임차가 유지되는 시간
      heartbeat-interval: 10s    # 기본 ttl / 6. ttl 의 1/3 이하여야 한다
      reuse-delay: 10s           # 만료된 번호를 다른 인스턴스가 가져가기 전에 비워 두는 시간
      acquire-timeout: 75s       # 기본 ttl + reuse-delay + 5s. 빈 번호가 없을 때 기다리는 시간
      initialize-schema: true    # (jdbc) 표가 없으면 만든다
      table-name: identifier_instance_lease        # (jdbc)
      collection-name: identifier_instance_lease   # (mongo)
      key-prefix: platform:identifier:instance-lease  # (redis)
```

`service-id` 가 없으면 **기동에 실패합니다.** 조용히 0 으로 도는 것이 서비스 간 식별자 충돌의 원인이기 때문입니다.
전환기에 임시로 허용하려면 `required: false` 를 두십시오(그 경우 노드 0 으로 돌고 임차도 하지 않습니다).

---

### 왜 노드 번호가 필요한가

TSID 는 `[timestamp 42][node 10][sequence 12]` 입니다. 마지막 12비트는 **밀리초당 시퀀스**라
한 프로세스 안에서는 충돌이 구조적으로 불가능합니다.

프로세스가 여럿이면 이야기가 다릅니다. 같은 노드 번호를 쓰는 두 프로세스는 같은 밀리초에
**같은 시퀀스에서 시작하므로 동일한 id 를 만듭니다**(확률이 아니라 확정입니다).
노드 번호는 그 프로세스들을 가르는 유일한 수단입니다.

### 노드 번호의 구성

```
node(10) = service-id(6)  |  instance-id(4)
           64개 서비스        서비스당 16 인스턴스
```

| | 스케일되나 | 배정 |
|---|---|---|
| `service-id` | 아니오 — 서비스는 늘지 않고 이미지도 설정도 다르다 | 정적. yaml 에 박고 배정표로 관리 |
| `instance-id` | 예 — 같은 이미지가 여러 개 뜬다 | **부팅 시 임차**(자동) |

레이아웃은 **고정입니다.** 인스턴스 번호를 어떻게 정하든 이미 발급된 id 의 형식은 흔들리지 않습니다.

### service-id 배정

번호가 겹치면 두 서비스의 id 가 충돌하고 **DB 는 그걸 잡아주지 않습니다.**
해시로 자동 배정하지 마십시오 — 조용히 겹칩니다. 배정표를 두고 사람이 관리하십시오.

범위(0..63)를 벗어나면 기동에 실패합니다. 잘라내면 다른 서비스와 같은 번호가 되기 때문입니다.

### instance-id 임차 (스케일아웃)

같은 서비스를 여러 개 띄우면 **인스턴스마다 다른 번호**가 필요합니다. k8s `Deployment` 는 파드에 순번이 없어서
(이름이 랜덤 해시) 배포 설정으로는 줄 수 없고, 파드 IP 해시는 조용히 겹칩니다.
그래서 **부팅할 때 공용 저장소에서 빈 번호를 임차**합니다. 설정할 것은 없습니다 — `instance-id` 를 비워 두면 됩니다.

```
식별자 노드 번호 = 115 (service=7, instance=3). 인스턴스 번호를 postgresql:identifier_instance_lease 에서 임차했다.
```

#### 번호가 정해지는 순서

| 조건 | 결과 |
|---|---|
| `instance-id` 를 줬다 | 그 값으로 고정. 임차하지 않는다(로컬 개발·테스트용 재정의) |
| `lease.enabled: false` | 인스턴스 0. 임차하지 않는다 |
| 그 외(기본) + 저장소가 있다 | **임차** |
| 그 외(기본) + 저장소가 없다 | 인스턴스 0 + 경고 로그(인프라 없는 로컬 실행). `lease.required: true` 면 **기동 실패** |

운영에서는 `lease.required: true` 를 권합니다 — 저장소 빈이 빠진 채(설정 실수) 조용히 인스턴스 0 으로 도는 일을 막습니다.

#### 저장소 (`lease.store: auto`)

서비스가 **이미 쓰는 저장소**를 그대로 씁니다. 위에서부터 처음 맞는 것:

1. `InstanceLeaseStore` 빈(직접 구현) — 있으면 항상 우선
2. `DataSource` 가 PostgreSQL → 표 `identifier_instance_lease` (없으면 부팅 때 만든다. `jdbc/identifierInstanceLease.sql`)
3. `ReactiveMongoTemplate` / `MongoTemplate` → 컬렉션 `identifier_instance_lease` (저절로 생긴다)
4. `RedisConnectionFactory` → 키 `platform:identifier:instance-lease:{service}:{slot}`

같은 종류의 빈이 여럿이면(주 빈 없이) 고를 수 없어 건너뜁니다 — 그때는 1번으로 직접 등록하십시오.
Redis 는 데이터를 잃을 수 있어(영속화 없는 재시작·페일오버) 가장 약합니다. 그래서 DB 가 있으면 DB 가 먼저이고,
Redis 는 DB 없는 애플리케이션(게이트웨이 등)에서만 자동 선택됩니다.

DB 계정에 DDL 권한이 없으면 표를 미리 만들어 두십시오(`jdbc/identifierInstanceLease.sql`).
표가 없고 만들지도 못하면 기동에 실패합니다.

#### 동작

- **부팅**: 한 번도 안 쓴 번호 → 가장 오래전에 만료된 번호 순으로 하나를 원자적으로 잡는다. 임차 빈은 애플리케이션의 다른 빈보다 먼저 초기화된다.
- **실행 중**: `heartbeat-interval` 마다 만료를 `지금 + ttl` 로 늦춘다. 살아 있는 인스턴스의 번호는 넘어가지 않는다(롤링 업데이트 중에도).
- **정상 종료**: 번호를 반납한다(`reuse-delay` 뒤 재사용). **강제 종료**: `ttl` 뒤 만료, `ttl + reuse-delay` 뒤 재사용.
- **17번째 인스턴스**: `acquire-timeout` 동안 빈 번호를 기다리다 **기동에 실패**한다. 메시지에 현재 임차 현황(번호=파드/pid)이 나온다.
  기다리는 이유는 16개를 꽉 채운 서비스의 롤링 업데이트 때문이다 — 강제 종료된 파드의 번호가 풀리는 데 `ttl + reuse-delay` 가 걸린다.

#### 임차를 잃으면 — id 발급을 멈춘다

갱신이 `ttl` 동안 한 번도 성공하지 못하면(저장소 장애·네트워크 단절·긴 정지) `TsidGenerator.generate()` 가
`IdentifierUnavailableException` 을 던집니다. 그 사이 번호가 다른 인스턴스에게 넘어갔을 수 있기 때문입니다.
**요청이 실패하는 쪽이 겹친 id 가 조용히 저장되는 쪽보다 낫습니다.**

- 멈춘 동안 준비 상태를 `REFUSING_TRAFFIC` 으로 내린다(readiness probe 를 쓰면 k8s 가 트래픽을 뺀다).
- 갱신·재임차는 계속 시도한다. 성공하면 저절로 재개하고 준비 상태를 되돌린다. 번호가 바뀔 수 있다(유일성·형식에 영향 없음).
- 저장소에서 내 기록이 사라졌거나 주인이 바뀐 것을 갱신 때 발견하면 `ttl` 이 남았어도 **즉시** 버린다.
- 짧은 실패는 넘긴다 — 기본값이면 갱신이 5번 연속 실패해도 발급은 계속된다.

#### 번호를 재사용해도 id 가 겹치지 않는 이유

TSID 의 앞 42비트는 **각 인스턴스의 벽시계**이고, 임차는 **저장소의 시계**로 판단합니다.

1. 인스턴스는 `갱신 요청을 보낸 시각 + ttl` 까지만 번호를 쓴다(단조 시계). 저장소의 만료는 `요청을 받은 시각 + ttl` 이라 항상 그보다 늦다.
   → 이전 주인은 저장소가 만료로 보기 **전에** 이미 멈췄다.
2. id 를 만든 **뒤에도** 임차가 유효한지 한 번 더 확인한다. 확인과 채번 사이에 프로세스가 멈췄다 깨어나도(GC),
   임차가 끝난 뒤의 시각이 찍힌 id 는 버려진다.
3. 번호는 `만료 + reuse-delay` 뒤에야 다른 인스턴스가 가져간다. 이전 주인의 마지막 id 와 새 주인의 첫 id 사이에
   저장소 기준 `reuse-delay` 이상이 비므로, **인스턴스 간 벽시계 차이가 `reuse-delay`(기본 10초)보다 작으면** 같은 (시각, 노드)가 나올 수 없다.
   NTP 로 맞춘 노드끼리는 수 ms 수준이다. 시계가 뒤로 가도 생성기는 시각을 되돌리지 않는다.
4. 게다가 방금 비워진 번호는 후보의 맨 뒤다 — 다른 15개가 다 찼을 때만 바로 다시 쓰인다.

⚠ `reuse-delay` 는 **노드 간 시계 오차의 허용치**입니다. 시계가 그보다 크게 어긋난 노드가 있으면 이 보장이 깨집니다.

#### 주의

- **빈 초기화 중에 id 를 만드는 빈**(`@PostConstruct`·생성자)은 임차 빈보다 늦게 만들어져야 합니다. 컴포넌트 스캔·자동설정으로
  등록된 빈은 저절로 그렇게 됩니다. 순서가 어긋나면 노드 0 을 받는 게 아니라 `IdentifierUnavailableException` 으로 바로 실패하므로,
  그때는 `@DependsOn("platformIdentifierInstanceLease")` 를 거십시오.
- `TsidGenerator.generate(nodeId)` 처럼 **노드 번호를 직접 넘기는 호출은 임차와 무관**합니다(번호 관리가 호출자 책임).
- 한 서비스는 최대 16 인스턴스입니다. 더 필요하면 노드 비트 분할(서비스 6 / 인스턴스 4)을 다시 봐야 합니다.
- 임차 갱신은 애플리케이션의 커넥션 풀을 씁니다(10초마다 잠깐). 풀이 `ttl` 넘게 고갈되면 갱신을 못 해 발급이 멈춥니다.

---

### 적용 시점

- **환경 후처리(`EnvironmentPostProcessor`)** — 빈 생성보다 먼저 돈다. `instance-id` 를 줬으면 여기서 번호를 고정하고,
  아니면 생성기를 **"임차 전에는 발급 불가"** 로 돌려놓는다. 자동설정이나 `@PostConstruct` 로 하면 그보다 앞서 id 를 만드는 빈이
  조용히 노드 0 을 받는다.
- **컨텍스트 초기화(`ApplicationContextInitializer`)** — 임차 빈을 설정 클래스 스캔보다 먼저 등록한다. 그래서 싱글턴 생성 때
  가장 먼저 초기화되고(= 임차), 가장 나중에 닫힌다(= 반납).
