package org.whiteprint.platform.adapter.identifier.lease

import java.time.Duration

/**
 * 인스턴스 번호(슬롯) 임차 저장소. **같은 서비스의 모든 인스턴스가 함께 보는 저장소**여야 한다.
 *
 * 구현이 지켜야 할 것:
 * - [tryAcquire] 는 **원자적**이다 — 같은 슬롯을 동시에 시도한 여럿 중 하나만 true 를 받는다.
 * - 만료 판단은 **저장소의 시계**로 한다. 인스턴스(파드)의 시계를 비교에 쓰지 않는다.
 * - 슬롯은 `만료 + reuseDelay` 가 지나야 다른 인스턴스가 가져갈 수 있다([reuseDelay] 의 이유는 [InstanceLease] 참고).
 *
 * 기본 구현: [JdbcInstanceLeaseStore](PostgreSQL), [MongoInstanceLeaseStore], [RedisInstanceLeaseStore].
 * 다른 저장소를 쓰려면 이 인터페이스의 빈을 등록하면 그것이 우선한다.
 */
interface InstanceLeaseStore {

    /**
     * [slot] 이 비어 있거나(한 번도 안 쓰임) `만료 + reuseDelay` 가 지났으면 [owner] 의 것으로 만들고 true.
     * 임차는 지금부터 [ttl] 동안 유효하다.
     */
    fun tryAcquire(serviceId: Int, slot: Int, owner: String, holder: String, ttl: Duration, reuseDelay: Duration): Boolean

    /**
     * [owner] 가 아직 [slot] 의 주인이면 만료를 지금부터 [ttl] 뒤로 늦추고 true.
     * 주인이 바뀌었거나 기록이 사라졌으면 false — 호출자는 그 슬롯을 **즉시** 버려야 한다.
     */
    fun renew(serviceId: Int, slot: Int, owner: String, ttl: Duration, reuseDelay: Duration): Boolean

    /** [owner] 의 것이면 지금 만료시킨다(기록은 남긴다 — `reuseDelay` 뒤에야 재사용된다). */
    fun release(serviceId: Int, slot: Int, owner: String, reuseDelay: Duration)

    /** 이 서비스의 슬롯 현황. 한 번도 안 쓰인 슬롯은 목록에 없다. 후보 순서와 진단 메시지에 쓴다. */
    fun snapshot(serviceId: Int, reuseDelay: Duration): List<SlotState>

    /** 로그용 이름. */
    val description: String

    /**
     * @param remainingMillis 만료까지 남은 시간(저장소 시계 기준). 음수면 그만큼 전에 만료됐다.
     */
    data class SlotState(val slot: Int, val holder: String, val remainingMillis: Long)
}
