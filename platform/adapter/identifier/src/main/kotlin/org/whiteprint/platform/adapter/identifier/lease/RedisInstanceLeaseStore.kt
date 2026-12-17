package org.whiteprint.platform.adapter.identifier.lease

import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Redis 임차 저장소. 슬롯마다 키 하나(`{prefix}:{서비스}:{슬롯}` = `owner|holder`).
 *
 * - 획득은 `SET NX PX` 한 번이다. 키의 수명을 `ttl + reuseDelay` 로 잡으므로 **키가 있는 동안은 재사용되지 않는다** —
 *   "만료 + reuseDelay 뒤에 재사용" 규칙이 키 만료 하나로 표현된다. 반납은 수명을 `reuseDelay` 로 줄인다.
 * - 갱신·반납은 "값이 내 것일 때만" 을 Lua 스크립트로 원자적으로 확인한다.
 * - 만료는 Redis 서버가 센다 — 파드 시계는 들어가지 않는다.
 *
 * ⚠ **DB 저장소보다 약하다.** Redis 가 데이터를 잃으면(영속화 없는 재시작, 복제 지연 중 페일오버) 살아 있는 인스턴스의
 * 키가 사라지고, 그 인스턴스가 다음 갱신에서 알아챌 때까지(최대 heartbeat-interval) 새 인스턴스가 같은 번호를 잡을 수 있다.
 * 그래서 자동 선택에서는 **DB 가 없는 애플리케이션(게이트웨이 등)에서만** 쓰인다 — id 를 저장하는 서비스는 자기 DB 를 쓴다.
 */
class RedisInstanceLeaseStore(
    connectionFactory: RedisConnectionFactory,
    private val keyPrefix: String = DEFAULT_KEY_PREFIX,
) : InstanceLeaseStore {

    private val redis = StringRedisTemplate(connectionFactory)

    override val description: String = "redis:$keyPrefix"

    override fun tryAcquire(serviceId: Int, slot: Int, owner: String, holder: String, ttl: Duration, reuseDelay: Duration): Boolean =
        redis.opsForValue().setIfAbsent(key(serviceId, slot), "$owner$SEPARATOR$holder", ttl.plus(reuseDelay)) == true

    override fun renew(serviceId: Int, slot: Int, owner: String, ttl: Duration, reuseDelay: Duration): Boolean =
        expireIfOwned(serviceId, slot, owner, ttl.plus(reuseDelay))

    override fun release(serviceId: Int, slot: Int, owner: String, reuseDelay: Duration) {
        expireIfOwned(serviceId, slot, owner, reuseDelay)
    }

    override fun snapshot(serviceId: Int, reuseDelay: Duration): List<InstanceLeaseStore.SlotState> =
        (0 until InstanceLease.SLOTS).mapNotNull { slot ->
            val key = key(serviceId, slot)
            val value = redis.opsForValue().get(key) ?: return@mapNotNull null
            val remaining = redis.getExpire(key, TimeUnit.MILLISECONDS)
            // 값을 읽은 뒤 키가 만료됐거나(-2) 수명이 없는 키(-1, 정상 경로로는 생기지 않는다)는 건너뛴다 —
            // 건너뛴 슬롯은 "안 쓰인 슬롯" 으로 시도되고, 실제로 키가 있으면 SET NX 가 거절한다.
            if (remaining == null || remaining < 0) return@mapNotNull null
            InstanceLeaseStore.SlotState(slot, value.substringAfter(SEPARATOR, ""), remaining - reuseDelay.toMillis())
        }

    private fun expireIfOwned(serviceId: Int, slot: Int, owner: String, lifetime: Duration): Boolean =
        redis.execute(EXPIRE_IF_OWNED, listOf(key(serviceId, slot)), "$owner$SEPARATOR", lifetime.toMillis().toString()) == 1L

    private fun key(serviceId: Int, slot: Int) = "$keyPrefix:$serviceId:$slot"

    companion object {
        const val DEFAULT_KEY_PREFIX = "platform:identifier:instance-lease"
        private const val SEPARATOR = "|"

        /** 값이 `owner|` 로 시작할 때만 수명을 바꾼다. 수명 0 은 즉시 삭제다. */
        private val EXPIRE_IF_OWNED = DefaultRedisScript(
            """
            local value = redis.call('GET', KEYS[1])
            if value and string.sub(value, 1, string.len(ARGV[1])) == ARGV[1] then
                return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """.trimIndent(),
            Long::class.javaObjectType,
        )
    }
}
