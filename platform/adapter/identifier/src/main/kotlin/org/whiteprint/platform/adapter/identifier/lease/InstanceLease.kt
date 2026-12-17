package org.whiteprint.platform.adapter.identifier.lease

import org.whiteprint.platform.adapter.identifier.IdentifierSettings
import java.time.Duration
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 이 프로세스의 **인스턴스 번호(0..15) 임차** — 같은 서비스의 인스턴스끼리 TSID 노드 번호가 겹치지 않게 한다.
 *
 * k8s `Deployment` 는 파드에 순번이 없어서(이름이 랜덤) 배포 설정으로는 인스턴스마다 다른 번호를 줄 수 없다.
 * 그래서 부팅할 때 공용 저장소([InstanceLeaseStore])에서 빈 슬롯을 하나 잡고, 도는 동안 주기적으로 갱신한다.
 *
 * ## 흐름
 * 1. [acquire] — 빈 슬롯을 원자적으로 잡는다. 못 잡으면 [Options.acquireTimeout] 까지 기다렸다가 기동을 실패시킨다.
 * 2. [heartbeat] — [Options.heartbeatInterval] 마다 만료를 `지금 + ttl` 로 늦춘다.
 * 3. [release] — 정상 종료 시 바로 만료시킨다. 죽은 프로세스의 슬롯은 `ttl` 뒤에 저절로 만료된다.
 *
 * ## 안전 규칙 (id 가 겹치지 않는 이유)
 *
 * **① 쥐고 있다고 믿는 시간 ≤ 저장소가 인정하는 시간.** 이 프로세스는 `갱신 요청을 보낸 시각 + ttl` 까지만
 * 번호를 쓴다(단조 시계 `nanoTime`). 저장소의 만료는 `요청을 받은 시각 + ttl` 이라 항상 그보다 늦다.
 * 갱신이 `ttl` 동안 한 번도 성공하지 못하면 [nodeId] 가 예외를 던져 **id 발급이 멈춘다** —
 * 저장소에 닿지 못하는 동안 슬롯이 남에게 넘어갔을 수 있기 때문이다. 발급을 계속하는 쪽이 훨씬 위험하다
 * (겹친 id 는 조용히 PK 충돌·이벤트 중복 판정으로 번진다). 멈춘 동안에도 갱신·재임차는 계속 시도하고,
 * 성공하면 저절로 재개된다(슬롯이 바뀔 수 있다 — id 형식과 유일성에는 영향이 없다).
 *
 * **② 슬롯은 `만료 + reuseDelay` 뒤에야 재사용된다.** TSID 의 앞 42비트는 **각 인스턴스의 벽시계**다.
 * 이전 주인 A 가 만든 id 의 시각은 A 의 시계로 "임차가 끝난 순간" 이하이고, 새 주인 B 의 id 는 B 의 시계로
 * "임차를 얻은 순간" 이상이다. 둘 사이에 저장소 기준으로 최소 [Options.reuseDelay] 가 비므로,
 * **두 인스턴스의 벽시계 차이가 reuseDelay 보다 작으면** 같은 (시각, 노드) 조합이 나올 수 없다.
 * (NTP 로 맞춘 노드끼리는 수 ms 수준이라 기본 10초면 넉넉하다. 시계가 뒤로 가도 생성기는 시각을 되돌리지 않고
 * 시퀀스를 이어 쓰므로, 한 인스턴스가 만든 id 의 시각은 "그 인스턴스가 본 가장 늦은 시각" 을 넘지 않는다.)
 * 여기에 더해 후보를 **한 번도 안 쓴 슬롯 → 가장 오래전에 만료된 슬롯** 순으로 고르므로,
 * 방금 비워진 슬롯은 다른 15개가 다 찼을 때만 다시 쓰인다.
 *
 * **③ 롤링 업데이트.** 살아 있는 파드는 갱신을 계속하므로 그 슬롯은 만료되지 않는다 — 새 파드는 다른 슬롯을 잡는다.
 *
 * 스레드: [nodeId] 는 락 없이 읽는다(id 발급 경로). [acquire]/[heartbeat]/[release] 는 서로 배타적이다.
 */
class InstanceLease(
    val serviceId: Int,
    private val store: InstanceLeaseStore,
    private val options: Options = Options(),
    /** 사람이 읽는 주인 이름(파드 이름 등). 진단용이고 소유 판정에는 쓰지 않는다. */
    val holder: String = defaultHolder(),
    private val listener: Listener = object : Listener {},
    private val nanoTime: () -> Long = System::nanoTime,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {

    /** 프로세스(정확히는 이 객체)마다 새로 만드는 소유 토큰 — 재시작한 같은 파드도 다른 주인이다. */
    val owner: String = UUID.randomUUID().toString()

    data class Options(
        /** 갱신 없이 임차가 유지되는 시간. 짧은 GC 정지·네트워크 끊김을 넘길 만큼 길어야 한다. */
        val ttl: Duration = Duration.ofSeconds(60),
        val heartbeatInterval: Duration = Duration.ofSeconds(10),
        /** 만료된 슬롯을 다른 인스턴스가 가져가기 전에 비워 두는 시간 — 인스턴스 간 벽시계 차이의 허용치. */
        val reuseDelay: Duration = Duration.ofSeconds(10),
        /**
         * 빈 슬롯이 없을 때 기다리는 시간. 기본은 `ttl + reuseDelay + 5s` — 강제 종료된 파드의 슬롯이
         * 풀릴 때까지는 기다려 준다(16개를 꽉 채워 도는 서비스의 롤링 업데이트가 이 경우다).
         */
        val acquireTimeout: Duration = ttl.plus(reuseDelay).plusSeconds(5),
        val acquirePollInterval: Duration = Duration.ofSeconds(1),
    ) {
        init {
            require(!ttl.isNegative && !ttl.isZero) { "ttl 은 0 보다 커야 한다: $ttl" }
            require(!heartbeatInterval.isNegative && !heartbeatInterval.isZero) { "heartbeat-interval 은 0 보다 커야 한다: $heartbeatInterval" }
            require(heartbeatInterval.multipliedBy(3) <= ttl) {
                "heartbeat-interval($heartbeatInterval) 은 ttl($ttl) 의 1/3 이하여야 한다 — " +
                    "갱신이 한두 번 실패해도 임차가 유지돼야 한다."
            }
            require(!reuseDelay.isNegative) { "reuse-delay 는 음수일 수 없다: $reuseDelay" }
            require(!acquireTimeout.isNegative) { "acquire-timeout 은 음수일 수 없다: $acquireTimeout" }
        }
    }

    /** 상태 변화 통지(로그·준비 상태 전환). 임차 스레드에서 불리므로 오래 붙잡지 않는다. */
    interface Listener {
        fun onAcquired(instanceId: Int, nodeId: Long, reacquired: Boolean) {}
        fun onLost(instanceId: Int, reason: String) {}
        fun onRenewalFailed(instanceId: Int, error: Exception, remainingMillis: Long) {}
        fun onReacquireFailed(error: Exception?) {}
        /** id 를 발급할 수 있는지가 바뀌었다. */
        fun onAvailabilityChanged(available: Boolean, reason: String?) {}
    }

    private class Held(val slot: Int, val nodeId: Long, val validUntilNanos: Long)

    private val lock = ReentrantLock()

    @Volatile
    private var held: Held? = null

    @Volatile
    private var unavailableReason: String = NOT_ACQUIRED

    @Volatile
    private var closed = false

    private var reportedAvailable = false

    /** 지금 쥐고 있는 인스턴스 번호. 없으면 null(임차 전·상실·종료). 유효 시각은 보지 않는다 — 진단용. */
    val instanceId: Int? get() = held?.slot

    /** 지금 id 를 발급해도 되는가. */
    val available: Boolean get() = held?.let { nanoTime() - it.validUntilNanos < 0 } ?: false

    /**
     * 지금 써도 되는 TSID 노드 번호. 임차가 없거나 유효 시각이 지났으면 [IdentifierUnavailableException].
     * id 발급마다 불리므로 가볍다(volatile 읽기 + `nanoTime`).
     */
    fun nodeId(): Long {
        val current = held ?: throw IdentifierUnavailableException(unavailableReason)
        if (nanoTime() - current.validUntilNanos >= 0) {
            throw IdentifierUnavailableException(
                "인스턴스 번호 ${current.slot} 의 임차를 ${options.ttl} 동안 갱신하지 못했다 — " +
                    "그 사이 다른 인스턴스가 같은 번호를 가져갔을 수 있어 id 발급을 멈춘다(저장소: ${store.description}). " +
                    "갱신이 다시 성공하면 재개된다."
            )
        }
        return current.nodeId
    }

    /**
     * 부팅 시 1회. 슬롯을 잡을 때까지 막는다. 저장소 오류는 그대로 던진다(기동 실패).
     *
     * @throws InstanceLeaseExhaustedException [Options.acquireTimeout] 안에 빈 슬롯이 나지 않았다.
     */
    fun acquire() {
        val deadline = nanoTime() + options.acquireTimeout.toNanos()
        while (true) {
            val acquired = lock.withLock {
                check(!closed) { "이미 반납한 임차다." }
                attempt()?.also {
                    held = it
                    reportedAvailable = true
                }
            }
            if (acquired != null) {
                listener.onAcquired(acquired.slot, acquired.nodeId, reacquired = false)
                return
            }
            if (nanoTime() - deadline >= 0) throw InstanceLeaseExhaustedException(exhaustedMessage())
            sleep(options.acquirePollInterval.toMillis())
        }
    }

    /**
     * 주기 작업 1회. 쥐고 있으면 갱신하고, 잃었으면 다시 잡는다. **예외를 던지지 않는다**(스케줄러가 멈추면 안 된다).
     */
    fun heartbeat() {
        lock.withLock {
            if (closed) return
            val current = held
            if (current != null) {
                val sentAt = nanoTime()
                val renewed = try {
                    store.renew(serviceId, current.slot, owner, options.ttl, options.reuseDelay)
                } catch (e: Exception) {
                    // 저장소에 닿지 못했다. 임차는 validUntil 까지 유효하므로 버리지 않고 다음 주기에 다시 시도한다.
                    val remaining = (current.validUntilNanos - nanoTime()) / 1_000_000
                    safely { listener.onRenewalFailed(current.slot, e, remaining) }
                    reportAvailability()
                    return
                }
                if (renewed) {
                    held = Held(current.slot, current.nodeId, sentAt + options.ttl.toNanos())
                } else {
                    // 주인이 바뀌었거나 기록이 사라졌다 — 유효 시각이 남았더라도 즉시 버린다.
                    val reason = "인스턴스 번호 ${current.slot} 의 임차를 잃었다(저장소 ${store.description} 에 이 인스턴스의 " +
                        "기록이 없다 — 만료 뒤 다른 인스턴스가 가져갔거나 기록이 지워졌다). 다시 임차할 때까지 id 발급을 멈춘다."
                    unavailableReason = reason
                    held = null
                    safely { listener.onLost(current.slot, reason) }
                }
            }
            if (held == null) {
                try {
                    val acquired = attempt()
                    if (acquired != null) {
                        held = acquired
                        safely { listener.onAcquired(acquired.slot, acquired.nodeId, reacquired = true) }
                    } else {
                        safely { listener.onReacquireFailed(null) }
                    }
                } catch (e: Exception) {
                    safely { listener.onReacquireFailed(e) }
                }
            }
            reportAvailability()
        }
    }

    /** 종료 시 1회. 이후 [nodeId] 는 예외를 던진다. 저장소 오류는 삼킨다 — 반납을 못 해도 ttl 뒤에 만료된다. */
    fun release() {
        lock.withLock {
            if (closed) return
            closed = true
            val current = held
            unavailableReason = "인스턴스 번호 임차를 반납했다(종료 중) — 더 이상 id 를 발급할 수 없다."
            held = null
            if (current != null) {
                runCatching { store.release(serviceId, current.slot, owner, options.reuseDelay) }
            }
        }
    }

    /** 한 바퀴: 한 번도 안 쓴 슬롯 → 가장 오래전에 만료된 슬롯 순으로 시도한다. 원자성은 저장소가 보장한다. */
    private fun attempt(): Held? {
        val states = store.snapshot(serviceId, options.reuseDelay).associateBy { it.slot }
        val unused = (0 until SLOTS).filter { it !in states }
        val reusable = states.values
            .filter { it.slot in 0 until SLOTS && it.remainingMillis + options.reuseDelay.toMillis() <= 0 }
            .sortedWith(compareBy({ it.remainingMillis }, { it.slot }))
            .map { it.slot }

        for (slot in unused + reusable) {
            val sentAt = nanoTime()
            if (store.tryAcquire(serviceId, slot, owner, holder, options.ttl, options.reuseDelay)) {
                return Held(slot, IdentifierSettings.nodeId(serviceId.toLong(), slot.toLong()), sentAt + options.ttl.toNanos())
            }
        }
        return null
    }

    private fun reportAvailability() {
        val now = available
        if (now == reportedAvailable) return
        reportedAvailable = now
        val reason = if (now) null else runCatching { nodeId() }.exceptionOrNull()?.message
        safely { listener.onAvailabilityChanged(now, reason) }
    }

    private fun exhaustedMessage(): String {
        val holders = runCatching {
            store.snapshot(serviceId, options.reuseDelay).sortedBy { it.slot }
                .joinToString { "${it.slot}=${it.holder}(${it.remainingMillis}ms)" }
        }.getOrElse { "조회 실패: ${it.message}" }
        return "서비스 $serviceId 의 인스턴스 번호 $SLOTS 개(0..${SLOTS - 1})가 모두 사용 중이라 ${options.acquireTimeout} 동안 " +
            "임차하지 못했다. 한 서비스는 최대 $SLOTS 인스턴스까지 띄울 수 있다 — 레플리카 수를 줄이거나, " +
            "비정상 종료된 인스턴스의 임차가 만료(ttl ${options.ttl} + reuse-delay ${options.reuseDelay})되기를 기다릴 것. " +
            "저장소: ${store.description}, 현재 임차(남은 시간): [$holders]"
    }

    private inline fun safely(block: () -> Unit) {
        runCatching(block)
    }

    companion object {
        const val SLOTS = IdentifierSettings.INSTANCE_SLOTS
        private const val NOT_ACQUIRED =
            "인스턴스 번호를 아직 임차하지 못했다 — 임차 전에는 id 를 발급할 수 없다."

        /** 파드 이름(HOSTNAME) → 호스트 이름 순. pid 를 붙여 같은 호스트의 여러 프로세스를 구분한다. */
        fun defaultHolder(): String {
            val host = System.getenv("HOSTNAME")?.takeIf { it.isNotBlank() }
                ?: System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
                ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("unknown")
            return "$host/${ProcessHandle.current().pid()}".take(200)
        }
    }
}

/** 지금은 id 를 발급할 수 없다 — 인스턴스 번호를 임차하지 못했거나 잃었다. */
class IdentifierUnavailableException(message: String) : IllegalStateException(message)

/** 빈 인스턴스 번호가 없다(한 서비스 16 인스턴스 초과). */
class InstanceLeaseExhaustedException(message: String) : IllegalStateException(message)
