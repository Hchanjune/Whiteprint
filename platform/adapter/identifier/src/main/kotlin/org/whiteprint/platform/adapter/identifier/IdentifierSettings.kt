package org.whiteprint.platform.adapter.identifier

import org.springframework.core.env.Environment
import java.time.Duration

/**
 * `platform.identifier.*` 를 읽는 한 곳. [TsidNodeIdEnvironmentPostProcessor] 와 임차 부트스트랩이
 * 같은 규칙으로 읽어야 해서 여기 모았다(둘이 따로 읽으면 한쪽만 임차 모드로 보는 어긋남이 생긴다).
 */
internal object IdentifierSettings {

    const val SERVICE_ID_PROPERTY = "platform.identifier.service-id"
    const val INSTANCE_ID_PROPERTY = "platform.identifier.instance-id"
    const val REQUIRED_PROPERTY = "platform.identifier.required"

    private const val LEASE = "platform.identifier.lease"
    const val LEASE_ENABLED_PROPERTY = "$LEASE.enabled"
    const val LEASE_REQUIRED_PROPERTY = "$LEASE.required"
    const val LEASE_STORE_PROPERTY = "$LEASE.store"
    const val LEASE_TTL_PROPERTY = "$LEASE.ttl"
    const val LEASE_HEARTBEAT_PROPERTY = "$LEASE.heartbeat-interval"
    const val LEASE_REUSE_DELAY_PROPERTY = "$LEASE.reuse-delay"
    const val LEASE_ACQUIRE_TIMEOUT_PROPERTY = "$LEASE.acquire-timeout"
    const val LEASE_INITIALIZE_SCHEMA_PROPERTY = "$LEASE.initialize-schema"
    const val LEASE_TABLE_PROPERTY = "$LEASE.table-name"
    const val LEASE_COLLECTION_PROPERTY = "$LEASE.collection-name"
    const val LEASE_KEY_PREFIX_PROPERTY = "$LEASE.key-prefix"

    /**
     * 10비트를 서비스 6 / 인스턴스 4 로 나눈다. 서비스가 12개라 64 는 넉넉하고,
     * 한 서비스를 16 인스턴스 넘게 띄울 일이 생기면 이 분할을 다시 봐야 한다
     * (바꿔도 유일성과 정렬은 유지되지만 같은 서비스의 노드 번호가 한 번 달라진다).
     */
    const val SERVICE_ID_BITS = 6
    const val INSTANCE_ID_BITS = 4
    const val MAX_SERVICE_ID = (1L shl SERVICE_ID_BITS) - 1
    const val MAX_INSTANCE_ID = (1L shl INSTANCE_ID_BITS) - 1
    const val INSTANCE_SLOTS = 1 shl INSTANCE_ID_BITS

    fun nodeId(serviceId: Long, instanceId: Long): Long = (serviceId shl INSTANCE_ID_BITS) or instanceId

    /** 미설정이면 null. */
    fun serviceId(environment: Environment): Long? =
        environment.getProperty(SERVICE_ID_PROPERTY)?.takeIf { it.isNotBlank() }
            ?.let { parse(it, SERVICE_ID_PROPERTY, MAX_SERVICE_ID) }

    /** 미설정이면 null — 그때 임차 모드가 된다. */
    fun instanceId(environment: Environment): Long? =
        environment.getProperty(INSTANCE_ID_PROPERTY)?.takeIf { it.isNotBlank() }
            ?.let { parse(it, INSTANCE_ID_PROPERTY, MAX_INSTANCE_ID) }

    fun serviceIdRequired(environment: Environment): Boolean =
        environment.getProperty(REQUIRED_PROPERTY, Boolean::class.java, true)

    fun leaseEnabled(environment: Environment): Boolean =
        environment.getProperty(LEASE_ENABLED_PROPERTY, Boolean::class.java, true)

    /** 인스턴스 번호를 임차로 정하는가 — service-id 가 있고, instance-id 를 직접 주지 않았고, 임차를 끄지 않았을 때. */
    fun leaseMode(environment: Environment): Boolean =
        serviceId(environment) != null && instanceId(environment) == null && leaseEnabled(environment)

    fun duration(environment: Environment, property: String, default: Duration): Duration {
        val raw = environment.getProperty(property)?.trim()
        if (raw.isNullOrEmpty()) return default
        return runCatching { org.springframework.boot.convert.DurationStyle.detectAndParse(raw) }
            .getOrElse { error("$property 는 기간이어야 한다(예: 60s, 500ms, PT1M): '$raw'") }
    }

    /**
     * 범위를 벗어나면 기동을 막는다 — 조용히 잘라내면 **다른 서비스/인스턴스와 같은 번호**가 될 수 있다.
     */
    private fun parse(raw: String, property: String, max: Long): Long {
        val value = raw.trim().toLongOrNull() ?: error("$property 는 숫자여야 한다: '$raw'")
        require(value in 0..max) { "$property 는 0..$max 범위여야 한다: $value" }
        return value
    }
}
