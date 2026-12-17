package org.whiteprint.platform.adapter.identifier.lease

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [InstanceLeaseStore] 구현이 지켜야 하는 규칙 — **실제 저장소**(PostgreSQL · MongoDB · Redis)에서 확인한다.
 * 원자성과 만료 판단이 저장소의 문장·시계에 달려 있어서 모사로는 검증이 안 된다.
 *
 * 테스트마다 다른 서비스 번호를 쓴다(같은 표·컬렉션을 공유해도 서로 간섭하지 않게).
 */
abstract class InstanceLeaseStoreContract {

    protected abstract val store: InstanceLeaseStore

    /** 테스트마다 새 서비스 번호. 구현이 시작 전에 해당 범위를 비워 둔다. */
    private var nextService = 100
    private fun service() = nextService++

    private val ttl = Duration.ofMillis(600)
    private val reuseDelay = Duration.ofMillis(600)
    private val long = Duration.ofSeconds(60)

    @Test
    @DisplayName("같은 번호를 동시에 잡으려 하면 정확히 하나만 성공한다")
    fun acquisitionOfOneSlotIsAtomic() {
        val service = service()
        val contenders = 12
        repeat(5) { slot ->
            val barrier = CyclicBarrier(contenders)
            val pool = Executors.newFixedThreadPool(contenders)
            val results = (1..contenders).map { n ->
                pool.submit<Boolean> {
                    barrier.await()
                    store.tryAcquire(service, slot, "owner-$n", "pod-$n", long, reuseDelay)
                }
            }.map { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            assertEquals(1, results.count { it }, "슬롯 $slot: 성공이 ${results.count { it }}건이다")
        }
    }

    @Test
    @DisplayName("16개 인스턴스가 동시에 떠도 서로 다른 번호를 받고, 17번째는 실패한다")
    fun sixteenConcurrentInstancesGetDistinctSlots() {
        val service = service()
        val options = InstanceLease.Options(acquireTimeout = Duration.ZERO)
        val leases = (1..16).map { InstanceLease(service, store, options, holder = "pod-$it") }
        val barrier = CyclicBarrier(16)
        val pool = Executors.newFixedThreadPool(16)
        // 동시에 같은 후보를 노리다 진 쪽은 다음 후보로 넘어가므로 한 바퀴에 전원이 잡는다.
        leases.map { pool.submit { barrier.await(); it.acquire() } }.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals((0..15).toSet(), leases.map { it.instanceId }.toSet())
        assertEquals(16, leases.map { it.nodeId() }.toSet().size)

        val failure = runCatching { InstanceLease(service, store, options, holder = "pod-17").acquire() }.exceptionOrNull()
        assertTrue(failure is InstanceLeaseExhaustedException, "17번째가 실패하지 않았다: $failure")
        assertTrue(failure!!.message!!.contains("pod-16"), failure.message)

        leases.forEach { it.release() }
    }

    @Test
    @DisplayName("살아 있는 번호는 못 가져가고, 만료 + reuse-delay 가 지나야 가져간다")
    fun expiredSlotIsReusableOnlyAfterReuseDelay() {
        val service = service()
        assertTrue(store.tryAcquire(service, 0, "a", "pod-a", ttl, reuseDelay))
        assertFalse(store.tryAcquire(service, 0, "b", "pod-b", ttl, reuseDelay), "살아 있는 번호를 가져갔다")

        Thread.sleep(800) // ttl(600) 은 지났고 reuse-delay(+600) 안
        assertFalse(store.tryAcquire(service, 0, "b", "pod-b", ttl, reuseDelay), "reuse-delay 안에 가져갔다")

        Thread.sleep(600) // 1400 > 1200
        assertTrue(store.tryAcquire(service, 0, "b", "pod-b", ttl, reuseDelay))
        assertFalse(store.renew(service, 0, "a", ttl, reuseDelay), "이전 주인의 갱신이 통했다")
        assertTrue(store.renew(service, 0, "b", ttl, reuseDelay))
    }

    @Test
    @DisplayName("갱신하는 동안은 ttl 이 몇 번을 지나도 넘어가지 않는다")
    fun renewalKeepsTheSlot() {
        val service = service()
        assertTrue(store.tryAcquire(service, 3, "a", "pod-a", ttl, reuseDelay))
        repeat(8) { // 2초 = ttl + reuse-delay 를 넘긴다
            Thread.sleep(250)
            assertTrue(store.renew(service, 3, "a", ttl, reuseDelay))
        }
        assertFalse(store.tryAcquire(service, 3, "b", "pod-b", ttl, reuseDelay))
    }

    @Test
    @DisplayName("주인이 아니면 갱신도 반납도 통하지 않는다")
    fun onlyTheOwnerCanRenewOrRelease() {
        val service = service()
        assertTrue(store.tryAcquire(service, 1, "a", "pod-a", long, reuseDelay))

        assertFalse(store.renew(service, 1, "stranger", long, reuseDelay))
        assertFalse(store.renew(service, 2, "a", long, reuseDelay), "임차한 적 없는 번호의 갱신이 통했다")
        store.release(service, 1, "stranger", reuseDelay)

        Thread.sleep(700) // 남이 반납했다면 reuse-delay 가 지나 넘어갔을 것이다
        assertFalse(store.tryAcquire(service, 1, "b", "pod-b", long, reuseDelay))
        assertTrue(store.renew(service, 1, "a", long, reuseDelay))
    }

    @Test
    @DisplayName("반납한 번호는 reuse-delay 뒤에 재사용된다 — ttl 을 기다리지 않는다")
    fun releasedSlotIsReusableAfterReuseDelay() {
        val service = service()
        assertTrue(store.tryAcquire(service, 5, "a", "pod-a", long, reuseDelay))
        store.release(service, 5, "a", reuseDelay)

        assertFalse(store.tryAcquire(service, 5, "b", "pod-b", long, reuseDelay), "반납 직후 바로 넘어갔다")
        Thread.sleep(800)
        assertTrue(store.tryAcquire(service, 5, "b", "pod-b", long, reuseDelay))
    }

    @Test
    @DisplayName("현황은 서비스별로, 남은 시간과 주인 이름을 돌려준다")
    fun snapshotReportsHoldersAndRemainingTime() {
        val service = service()
        val other = service()
        assertTrue(store.tryAcquire(service, 2, "a", "pod-a", long, reuseDelay))
        assertTrue(store.tryAcquire(service, 9, "b", "pod-b", ttl, reuseDelay))
        assertTrue(store.tryAcquire(other, 4, "c", "pod-c", long, reuseDelay))

        val states = store.snapshot(service, reuseDelay).associateBy { it.slot }

        assertEquals(setOf(2, 9), states.keys)
        assertEquals("pod-a", states.getValue(2).holder)
        assertTrue(states.getValue(2).remainingMillis in 50_000..60_000, "${states.getValue(2)}")
        assertTrue(states.getValue(9).remainingMillis in 0..600, "${states.getValue(9)}")
    }

    @Test
    @DisplayName("주인 이름에 특수문자가 있어도 그대로 저장된다")
    fun holderIsStoredVerbatim() {
        val service = service()
        val holder = "\$pod|'name\"/1234"
        assertTrue(store.tryAcquire(service, 0, "a", holder, long, reuseDelay))
        assertEquals(holder, store.snapshot(service, reuseDelay).single().holder)
        assertTrue(store.renew(service, 0, "a", long, reuseDelay))
    }
}
