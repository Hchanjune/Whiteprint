package org.whiteprint.platform.adapter.identifier.lease

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.connection.RedisPassword
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import java.time.Duration
import java.util.UUID

/**
 * [InstanceLeaseStoreContract] — 실제 [RedisInstanceLeaseStore] 를 로컬 Redis 로 검증한다.
 * 실행마다 새 키 접두어를 쓰고 끝나면 그 접두어의 키만 지운다.
 *
 * 접속 실패 시 skip. override: IDENTIFIER_LEASE_REDIS_HOST / _PORT / _USER / _PASSWORD
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisInstanceLeaseStoreVerificationTest : InstanceLeaseStoreContract() {

    private val host = System.getenv("IDENTIFIER_LEASE_REDIS_HOST") ?: "192.168.0.12"
    private val port = (System.getenv("IDENTIFIER_LEASE_REDIS_PORT") ?: "6379").toInt()
    private val user = System.getenv("IDENTIFIER_LEASE_REDIS_USER")
    private val password = System.getenv("IDENTIFIER_LEASE_REDIS_PASSWORD")
    private val prefix = "whiteprint:test:identifier-lease:${UUID.randomUUID()}"

    private var available = false
    private var unavailableBecause: Throwable? = null
    private lateinit var connectionFactory: LettuceConnectionFactory
    override lateinit var store: InstanceLeaseStore

    @BeforeAll
    fun setUp() {
        available = runCatching {
            val server = RedisStandaloneConfiguration(host, port).apply {
                if (!user.isNullOrBlank()) username = user
                if (!this@RedisInstanceLeaseStoreVerificationTest.password.isNullOrBlank()) {
                    password = RedisPassword.of(this@RedisInstanceLeaseStoreVerificationTest.password)
                }
            }
            val clientOptions = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(3)).build()
            connectionFactory = LettuceConnectionFactory(server, clientOptions).apply { afterPropertiesSet(); start() }
            connectionFactory.connection.use { it.ping() }
            store = RedisInstanceLeaseStore(connectionFactory, prefix)
        }.onFailure { unavailableBecause = it }.isSuccess
    }

    @AfterAll
    fun tearDown() {
        if (!available) return
        runCatching {
            val redis = StringRedisTemplate(connectionFactory)
            redis.keys("$prefix:*").takeIf { it.isNotEmpty() }?.let { redis.delete(it) }
            connectionFactory.destroy()
        }
    }

    @BeforeEach
    fun requireRedis() {
        assumeTrue(available, "로컬 Redis($host:$port) 접속 불가 — 검증 skip ($unavailableBecause)")
    }
}
