package org.whiteprint.platform.adapter.identifier.lease

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 임차 규칙 검증 — 시계를 테스트가 돌린다(저장소 시계와 인스턴스의 단조 시계를 같은 가짜 시계에 묶는다).
 *
 * 기본값: ttl 60s · heartbeat 10s · reuse-delay 10s.
 */
class InstanceLeaseTest {

    private val clock = AtomicLong(1_000_000)
    private val store = InMemoryInstanceLeaseStore { clock.get() }
    private val service = 7

    private fun advance(duration: Duration) {
        clock.addAndGet(duration.toMillis())
    }

    private class Events : InstanceLease.Listener {
        val log = CopyOnWriteArrayList<String>()
        override fun onAcquired(instanceId: Int, nodeId: Long, reacquired: Boolean) {
            log += if (reacquired) "reacquired:$instanceId" else "acquired:$instanceId"
        }
        override fun onLost(instanceId: Int, reason: String) { log += "lost:$instanceId" }
        override fun onRenewalFailed(instanceId: Int, error: Exception, remainingMillis: Long) { log += "renewal-failed:$instanceId" }
        override fun onReacquireFailed(error: Exception?) { log += "reacquire-failed" }
        override fun onAvailabilityChanged(available: Boolean, reason: String?) { log += "available:$available" }
    }

    private fun lease(
        options: InstanceLease.Options = InstanceLease.Options(acquireTimeout = Duration.ZERO),
        name: String = "pod",
        events: InstanceLease.Listener = object : InstanceLease.Listener {},
        serviceId: Int = service,
    ) = InstanceLease(
        serviceId, store, options, holder = name, listener = events,
        nanoTime = { clock.get() * 1_000_000 },
        // 기다리는 동안 가짜 시계가 흐른다.
        sleep = { millis -> clock.addAndGet(millis) },
    )

    private fun InstanceLease.acquired() = also { it.acquire() }

    // ---------- 획득 ----------

    @Test
    @DisplayName("노드 번호 = service-id(6비트) | 임차한 인스턴스 번호(4비트)")
    fun nodeIdComposesServiceAndLeasedSlot() {
        val first = lease().acquired()
        val second = lease().acquired()
        assertEquals(0, first.instanceId)
        assertEquals(1, second.instanceId)
        assertEquals((7L shl 4) or 0, first.nodeId())
        assertEquals((7L shl 4) or 1, second.nodeId())
    }

    @Test
    @DisplayName("16개 인스턴스가 동시에 떠도 서로 다른 번호를 받는다")
    fun concurrentInstancesGetDistinctSlots() {
        repeat(20) { round ->
            store.wipe()
            val leases = (1..16).map { lease(name = "pod-$it") }
            val barrier = CyclicBarrier(16)
            val pool = Executors.newFixedThreadPool(16)
            val futures = leases.map { pool.submit { barrier.await(); it.acquire() } }
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()

            assertEquals((0..15).toSet(), leases.map { it.instanceId }.toSet(), "라운드 $round: 번호가 겹쳤다")
        }
    }

    @Test
    @DisplayName("17번째 인스턴스는 기동에 실패한다 — 현재 임차 현황을 메시지에 싣는다")
    fun seventeenthInstanceFailsFast() {
        repeat(16) { lease(name = "pod-$it").acquire() }

        val failure = assertThrows(InstanceLeaseExhaustedException::class.java) { lease(name = "pod-16").acquire() }

        assertTrue(failure.message!!.contains("최대 16 인스턴스"), failure.message)
        assertTrue(failure.message!!.contains("15=pod-15"), failure.message)
    }

    @Test
    @DisplayName("빈 번호가 없으면 acquire-timeout 까지 기다린다 — 죽은 인스턴스의 임차가 풀리면 그것을 받는다")
    fun waitsForAnExpiringSlot() {
        repeat(16) { lease(name = "dead-$it").acquire() } // 갱신하지 않는다 = 전부 죽었다

        // 기본 acquire-timeout = ttl + reuse-delay + 5s. sleep 이 가짜 시계를 돌린다.
        val newcomer = lease(InstanceLease.Options(), name = "new").acquired()

        assertTrue(newcomer.instanceId in 0..15)
        assertTrue(clock.get() - 1_000_000 >= 70_000, "ttl + reuse-delay 가 지나기 전에 가져갔다")
    }

    @Test
    @DisplayName("서비스가 다르면 번호 공간도 다르다")
    fun slotsAreScopedPerService() {
        val a = lease(serviceId = 1).acquired()
        val b = lease(serviceId = 2).acquired()
        assertEquals(0, a.instanceId)
        assertEquals(0, b.instanceId)
        assertNotEquals(a.nodeId(), b.nodeId())
    }

    // ---------- 만료와 재사용 ----------

    @Test
    @DisplayName("죽은 인스턴스의 번호는 ttl + reuse-delay 가 지나야 재사용된다 — 그 전에는 절대 넘어가지 않는다")
    fun expiredSlotIsReusedOnlyAfterTtlPlusReuseDelay() {
        val leases = (0..15).map { lease(name = "pod-$it").acquired() }
        val survivors = leases.drop(1) // 0번만 죽는다(갱신 안 함)

        advance(Duration.ofSeconds(59))
        survivors.forEach { it.heartbeat() }
        assertThrows(InstanceLeaseExhaustedException::class.java) { lease(name = "new").acquire() }

        // ttl 은 지났지만 reuse-delay 안이다 — 아직 못 가져간다.
        advance(Duration.ofSeconds(10))
        survivors.forEach { it.heartbeat() }
        assertThrows(InstanceLeaseExhaustedException::class.java) { lease(name = "new").acquire() }

        advance(Duration.ofSeconds(1)) // 60 + 10 경과
        survivors.forEach { it.heartbeat() }
        assertEquals(0, lease(name = "new").acquired().instanceId)
    }

    @Test
    @DisplayName("이전 주인은 새 주인이 가져가기 reuse-delay 전에 이미 발급을 멈췄다 — 같은 번호를 동시에 쓰는 구간이 없다")
    fun previousHolderStopsBeforeSlotCanBeReused() {
        val stalled = lease(name = "stalled").acquired() // 갱신이 멈춘 인스턴스(네트워크 단절 등)

        advance(Duration.ofSeconds(60).minusMillis(1))
        assertTrue(stalled.available)

        advance(Duration.ofMillis(1)) // 정확히 ttl
        assertFalse(stalled.available)
        assertThrows(IdentifierUnavailableException::class.java) { stalled.nodeId() }

        // 이 시점부터 reuse-delay 동안은 아무도 그 번호를 못 쓴다.
        assertFalse(store.tryAcquire(service, 0, "other", "other", Duration.ofSeconds(60), Duration.ofSeconds(10)))
        advance(Duration.ofSeconds(10))
        assertTrue(store.tryAcquire(service, 0, "other", "other", Duration.ofSeconds(60), Duration.ofSeconds(10)))
    }

    @Test
    @DisplayName("한 번도 안 쓴 번호 → 가장 오래전에 만료된 번호 순으로 고른다 — 방금 비워진 번호는 마지막이다")
    fun prefersUnusedThenOldestExpired() {
        val first = lease(name = "a").acquired()   // 0
        advance(Duration.ofSeconds(5))
        val second = lease(name = "b").acquired()  // 1
        first.release()
        advance(Duration.ofSeconds(5))
        second.release()
        advance(Duration.ofMinutes(5))             // 둘 다 재사용 가능

        // 안 쓴 번호(2..15)가 먼저 나간다.
        val fresh = (2..15).map { lease(name = "fresh-$it").acquired().instanceId }
        assertEquals((2..15).toList(), fresh)

        // 그다음은 먼저 비워진 0, 그다음이 1.
        assertEquals(0, lease(name = "x").acquired().instanceId)
        assertEquals(1, lease(name = "y").acquired().instanceId)
    }

    @Test
    @DisplayName("정상 종료는 번호를 반납한다 — reuse-delay 뒤 재사용되고, 반납한 쪽은 더 이상 발급하지 못한다")
    fun releaseFreesTheSlotAfterReuseDelay() {
        val leaving = lease(name = "leaving").acquired()
        val owner = leaving.owner
        leaving.release()

        assertNull(leaving.instanceId)
        assertThrows(IdentifierUnavailableException::class.java) { leaving.nodeId() }
        assertEquals(owner, store.ownerOf(service, 0), "기록은 남는다(만료 시각만 당긴다)")

        assertFalse(store.tryAcquire(service, 0, "next", "next", Duration.ofSeconds(60), Duration.ofSeconds(10)))
        advance(Duration.ofSeconds(10))
        assertTrue(store.tryAcquire(service, 0, "next", "next", Duration.ofSeconds(60), Duration.ofSeconds(10)))

        // 반납 뒤의 heartbeat 는 아무것도 하지 않는다(남의 것이 된 번호를 건드리지 않는다).
        leaving.heartbeat()
        assertEquals("next", store.ownerOf(service, 0))
    }

    @Test
    @DisplayName("롤링 업데이트: 살아 있는 이전 파드의 번호는 새 파드가 가져가지 못한다")
    fun rollingUpdateNeverTakesALiveSlot() {
        val old = lease(name = "old").acquired()
        repeat(30) { // 5분 동안 old 는 계속 갱신한다
            advance(Duration.ofSeconds(10))
            old.heartbeat()
        }

        val new = lease(name = "new").acquired()

        assertEquals(0, old.instanceId)
        assertEquals(1, new.instanceId)
        assertTrue(old.available)
    }

    // ---------- 갱신 실패 ----------

    @Test
    @DisplayName("갱신이 잠깐 실패해도 ttl 안에서는 계속 발급한다 — 짧은 GC·네트워크 끊김을 넘긴다")
    fun shortRenewalFailuresAreTolerated() {
        val events = Events()
        val lease = lease(events = events).acquired()

        store.failing = true
        repeat(5) { // 50초 동안 갱신 실패
            advance(Duration.ofSeconds(10))
            lease.heartbeat()
            assertTrue(lease.available)
            assertEquals((7L shl 4), lease.nodeId())
        }
        store.failing = false
        advance(Duration.ofSeconds(5))
        lease.heartbeat() // 55초째에 회복

        advance(Duration.ofSeconds(50)) // 회복 시점부터 다시 60초가 보장된다
        assertTrue(lease.available)
        assertEquals(listOf("acquired:0") + List(5) { "renewal-failed:0" }, events.log)
    }

    @Test
    @DisplayName("갱신이 ttl 동안 한 번도 성공하지 못하면 발급을 멈춘다 — 그 사이 번호가 넘어갔을 수 있다")
    fun stopsGeneratingWhenRenewalFailsForTtl() {
        val events = Events()
        val lease = lease(events = events).acquired()

        store.failing = true
        repeat(6) {
            advance(Duration.ofSeconds(10))
            lease.heartbeat()
        }

        assertFalse(lease.available)
        val failure = assertThrows(IdentifierUnavailableException::class.java) { lease.nodeId() }
        assertTrue(failure.message!!.contains("갱신하지 못했다"), failure.message)
        assertEquals("available:false", events.log.last())
    }

    @Test
    @DisplayName("멈춘 뒤 저장소가 돌아오고 번호가 아직 내 것이면 같은 번호로 재개한다")
    fun resumesWithSameSlotWhenStillOwned() {
        val events = Events()
        val lease = lease(events = events).acquired()
        store.failing = true
        repeat(7) {
            advance(Duration.ofSeconds(10))
            lease.heartbeat()
        }
        assertFalse(lease.available)

        store.failing = false
        lease.heartbeat() // 70초째 — 아무도 안 가져갔다(다른 인스턴스가 없다)

        assertTrue(lease.available)
        assertEquals(0, lease.instanceId)
        assertEquals("available:true", events.log.last())
    }

    @Test
    @DisplayName("멈춘 사이 다른 인스턴스가 번호를 가져갔으면 버리고 다른 번호를 다시 임차한다")
    fun reacquiresAnotherSlotWhenTakenOver() {
        val events = Events()
        val partitioned = lease(name = "partitioned", events = events).acquired() // 0
        (1..15).forEach { lease(name = "pod-$it").acquire() }                       // 1..15, 이후 갱신 안 함(죽음)

        advance(Duration.ofSeconds(71)) // 전부 만료 + reuse-delay 경과. partitioned 는 그동안 저장소에 못 닿았다.
        assertFalse(partitioned.available)

        // 새 인스턴스가 가장 오래전에 만료된 0번을 가져간다.
        val taker = lease(name = "taker").acquired()
        assertEquals(0, taker.instanceId)

        partitioned.heartbeat() // 돌아와 보니 0번은 남의 것

        assertTrue(partitioned.available)
        assertNotEquals(0, partitioned.instanceId)
        assertNotEquals(taker.nodeId(), partitioned.nodeId())
        assertTrue(events.log.containsAll(listOf("lost:0", "reacquired:${partitioned.instanceId}")), events.log.toString())
    }

    @Test
    @DisplayName("기록이 사라지면(저장소 초기화) 유효 시각이 남았어도 즉시 버리고 다시 임차한다")
    fun dropsImmediatelyWhenRecordVanishes() {
        val events = Events()
        val lease = lease(events = events).acquired()
        store.wipe()
        store.tryAcquire(service, 0, "intruder", "intruder", Duration.ofSeconds(60), Duration.ofSeconds(10))

        advance(Duration.ofSeconds(10))
        lease.heartbeat()

        assertEquals(1, lease.instanceId, "남의 것이 된 0번을 계속 쓰면 안 된다")
        assertEquals(listOf("acquired:0", "lost:0", "reacquired:1"), events.log)
    }

    @Test
    @DisplayName("잃은 뒤 빈 번호가 없으면 발급을 멈춘 채 계속 시도하고, 자리가 나면 재개한다")
    fun keepsRetryingWhenNoSlotIsFreeAfterLoss() {
        val events = Events()
        val lease = lease(events = events).acquired()
        store.wipe()
        val others = (0..15).map { lease(name = "pod-$it").acquired() }

        advance(Duration.ofSeconds(10))
        others.forEach { it.heartbeat() }
        lease.heartbeat()

        assertFalse(lease.available)
        assertThrows(IdentifierUnavailableException::class.java) { lease.nodeId() }
        assertTrue(events.log.containsAll(listOf("lost:0", "reacquire-failed", "available:false")), events.log.toString())

        others[3].release()
        advance(Duration.ofSeconds(10))
        others.filterIndexed { i, _ -> i != 3 }.forEach { it.heartbeat() }
        lease.heartbeat()

        assertEquals(3, lease.instanceId)
        assertTrue(lease.available)
    }

    @Test
    @DisplayName("heartbeat 는 저장소가 무슨 예외를 던져도 밖으로 내보내지 않는다 — 스케줄러가 멈추면 안 된다")
    fun heartbeatNeverThrows() {
        val lease = lease().acquired()
        store.failing = true
        repeat(20) {
            advance(Duration.ofSeconds(10))
            lease.heartbeat()
        }
        store.failing = false
        lease.heartbeat()
        assertTrue(lease.available)
    }

    @Test
    @DisplayName("부팅 시 저장소에 닿지 못하면 기동이 실패한다 — 번호 없이 뜨지 않는다")
    fun acquireFailsWhenStoreIsDown() {
        store.failing = true
        assertThrows(IllegalStateException::class.java) { lease().acquire() }
    }

    // ---------- 안전 불변식 ----------

    @Test
    @DisplayName("무작위 장애 시뮬레이션: 어느 순간에도 같은 번호로 발급 가능한 인스턴스는 하나뿐이다")
    fun noTwoInstancesEverShareASlot() {
        val random = Random(20261217)
        val alive = ArrayList<InstanceLease>()
        val stalledUntil = HashMap<InstanceLease, Int>() // 이 단계까지 갱신을 못 한다(긴 GC 정지·네트워크 단절)
        var born = 0
        var stalledPastTtl = 0

        repeat(20_000) { step ->
            advance(Duration.ofMillis(random.nextLong(500, 4_000)))

            val iterator = alive.iterator()
            while (iterator.hasNext()) {
                val lease = iterator.next()
                if ((stalledUntil[lease] ?: -1) >= step) {
                    if (!lease.available) stalledPastTtl++
                    continue
                }
                when (random.nextInt(100)) {
                    in 0..1 -> iterator.remove()                      // 강제 종료(반납 없음)
                    in 2..3 -> { lease.release(); iterator.remove() } // 정상 종료
                    in 4..8 -> stalledUntil[lease] = step + random.nextInt(5, 60)
                    in 9..20 -> Unit                                  // 이번 갱신만 거른다
                    else -> lease.heartbeat()
                }
            }
            if (random.nextInt(100) < 20) store.failing = !store.failing // 저장소 장애가 오락가락
            if (!store.failing && alive.size < 20 && random.nextInt(100) < 40) {
                val newcomer = lease(name = "pod-${born++}")
                if (runCatching { newcomer.acquire() }.isSuccess) alive += newcomer
            }

            val holders = alive.filter { it.available }.groupBy { it.nodeId() }
            holders.forEach { (nodeId, sharing) ->
                assertEquals(1, sharing.size, "단계 $step: 노드 $nodeId 를 ${sharing.map { it.holder }} 가 동시에 쓴다")
            }
        }
        assertTrue(born > 100, "시뮬레이션이 충분히 돌지 않았다: $born")
        assertTrue(stalledPastTtl > 100, "ttl 을 넘긴 정지가 충분히 나오지 않았다: $stalledPastTtl")
    }

    // ---------- 설정 ----------

    @Test
    @DisplayName("heartbeat-interval 이 ttl 의 1/3 보다 길면 거부한다 — 한두 번의 실패로 임차를 잃게 된다")
    fun rejectsHeartbeatTooCloseToTtl() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            InstanceLease.Options(ttl = Duration.ofSeconds(30), heartbeatInterval = Duration.ofSeconds(15))
        }
        assertTrue(failure.message!!.contains("1/3"), failure.message)
    }

    @Test
    @DisplayName("기본 acquire-timeout 은 ttl + reuse-delay + 5초다")
    fun defaultAcquireTimeoutCoversExpiry() {
        assertEquals(Duration.ofSeconds(75), InstanceLease.Options().acquireTimeout)
        assertEquals(Duration.ofSeconds(37), InstanceLease.Options(ttl = Duration.ofSeconds(30), reuseDelay = Duration.ofSeconds(2)).acquireTimeout)
    }
}
