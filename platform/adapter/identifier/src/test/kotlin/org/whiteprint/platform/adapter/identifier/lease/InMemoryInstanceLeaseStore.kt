package org.whiteprint.platform.adapter.identifier.lease

import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/**
 * 테스트용 저장소. 시계([nowMillis])를 테스트가 직접 돌린다 — 만료·재사용 시점을 정확히 찌르기 위해서다.
 * 규칙은 실제 저장소와 같다: 슬롯은 `만료 + reuseDelay` 가 지나야 다른 주인이 가져간다.
 */
class InMemoryInstanceLeaseStore(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : InstanceLeaseStore {

    private class Row(var owner: String, var holder: String, var expiresAt: Long)

    private val rows = HashMap<Pair<Int, Int>, Row>()

    /** 켜면 모든 호출이 실패한다 — 저장소 장애 모사. */
    @Volatile
    var failing = false

    val calls = AtomicLong()

    override val description = "memory"

    private fun enter() {
        calls.incrementAndGet()
        if (failing) throw IllegalStateException("저장소에 닿지 못했다(모사)")
    }

    @Synchronized
    override fun tryAcquire(serviceId: Int, slot: Int, owner: String, holder: String, ttl: Duration, reuseDelay: Duration): Boolean {
        enter()
        val now = nowMillis()
        val row = rows[serviceId to slot]
        if (row != null && row.expiresAt + reuseDelay.toMillis() > now) return false
        rows[serviceId to slot] = Row(owner, holder, now + ttl.toMillis())
        return true
    }

    @Synchronized
    override fun renew(serviceId: Int, slot: Int, owner: String, ttl: Duration, reuseDelay: Duration): Boolean {
        enter()
        val row = rows[serviceId to slot]?.takeIf { it.owner == owner } ?: return false
        row.expiresAt = nowMillis() + ttl.toMillis()
        return true
    }

    @Synchronized
    override fun release(serviceId: Int, slot: Int, owner: String, reuseDelay: Duration) {
        enter()
        val row = rows[serviceId to slot]?.takeIf { it.owner == owner } ?: return
        row.expiresAt = minOf(row.expiresAt, nowMillis())
    }

    @Synchronized
    override fun snapshot(serviceId: Int, reuseDelay: Duration): List<InstanceLeaseStore.SlotState> {
        enter()
        val now = nowMillis()
        return rows.filterKeys { it.first == serviceId }
            .map { (key, row) -> InstanceLeaseStore.SlotState(key.second, row.holder, row.expiresAt - now) }
    }

    /** 기록이 통째로 사라진 상황(저장소 초기화) 모사. */
    @Synchronized
    fun wipe() = rows.clear()

    @Synchronized
    fun ownerOf(serviceId: Int, slot: Int): String? = rows[serviceId to slot]?.owner
}
