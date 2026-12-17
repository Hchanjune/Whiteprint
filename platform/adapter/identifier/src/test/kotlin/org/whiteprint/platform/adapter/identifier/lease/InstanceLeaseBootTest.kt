package org.whiteprint.platform.adapter.identifier.lease

import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.ReadinessState
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.logging.DeferredLogFactory
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ApplicationListener
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.stereotype.Component
import org.whiteprint.platform.adapter.identifier.TsidNodeIdEnvironmentPostProcessor
import org.whiteprint.platform.adapter.identifier.TsidNodeIdEnvironmentPostProcessorTest
import org.whiteprint.platform.core.kernel.identifier.TsidGenerator
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

/** 빈 초기화 중에 id 를 만드는 평범한 컴포넌트 — 임차가 그보다 먼저 끝나 있어야 한다. */
@Component
@ConditionalOnProperty("test.id-at-init")
class IdAtInit {
    val nodeId: Long = (TsidGenerator.generate() ushr 12) and 1023L
}

/**
 * 임차 배선 검증 — 실제로 `SpringApplication` 을 띄운다.
 * `spring.factories` 등록, 빈 순서, 저장소 선택, 종료 시 반납, 주기 갱신이 여기서만 확인된다.
 */
class InstanceLeaseBootTest {

    private val store = InMemoryInstanceLeaseStore()

    @AfterEach
    fun resetNodeId() {
        TsidGenerator.configure(0)
    }

    private fun boot(
        vararg properties: String,
        beans: Map<String, Any> = mapOf("leaseStore" to store),
        listeners: List<ApplicationListener<*>> = emptyList(),
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(TsidNodeIdEnvironmentPostProcessorTest.TestApplication::class.java)
            .web(WebApplicationType.NONE)
            .properties(*properties, "spring.main.banner-mode=off")
            .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                beans.forEach { (name, bean) -> context.beanFactory.registerSingleton(name, bean) }
            })
            .listeners(*listeners.toTypedArray())
            .run()

    private fun causeChain(throwable: Throwable): List<String> =
        generateSequence(throwable, Throwable::cause).mapNotNull { it.message }.toList()

    private fun nodeIdOfGeneratedId(): Long = (TsidGenerator.generate() ushr 12) and 1023L

    private fun await(timeout: Duration = Duration.ofSeconds(10), condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "조건이 $timeout 안에 충족되지 않았다" }
            Thread.sleep(20)
        }
    }

    // ---------- 임차 ----------

    @Test
    @DisplayName("instance-id 를 안 주면 부팅 때 저장소에서 번호를 임차한다 — 같은 서비스의 두 인스턴스는 다른 번호를 받는다")
    fun leasesDistinctInstanceIdsPerContext() {
        boot("platform.identifier.service-id=7").use { first ->
            assertEquals(112L, nodeIdOfGeneratedId()) // 7 shl 4 or 0
            val firstIds = (1..2_000).map { TsidGenerator.generate() }.toSet()

            boot("platform.identifier.service-id=7").use { second ->
                assertEquals(0, first.getBean(InstanceLeaseLifecycle::class.java).instanceId)
                assertEquals(1, second.getBean(InstanceLeaseLifecycle::class.java).instanceId)
                assertEquals(113L, nodeIdOfGeneratedId())
                val secondIds = (1..2_000).map { TsidGenerator.generate() }.toSet()
                assertTrue(firstIds.intersect(secondIds).isEmpty(), "인스턴스가 다른데 겹친 id 가 있다")
            }
            // 나중 컨텍스트가 닫히면 남아 있는 임차로 돌아간다(한 JVM 에 컨텍스트가 여럿인 테스트 환경).
            assertEquals(112L, nodeIdOfGeneratedId())
        }
    }

    @Test
    @DisplayName("임차 빈이 다른 컴포넌트보다 먼저 초기화된다 — 빈 초기화 중에 만든 id 도 임차한 번호를 받는다")
    fun leaseIsAcquiredBeforeOtherBeans() {
        store.tryAcquire(7, 0, "someone", "other-pod", Duration.ofMinutes(5), Duration.ZERO) // 0번은 다른 인스턴스가 쓰는 중

        boot("platform.identifier.service-id=7", "test.id-at-init=true").use { context ->
            assertEquals(113L, context.getBean(IdAtInit::class.java).nodeId) // 조용한 노드 0(=112)이 아니다
        }
    }

    @Test
    @DisplayName("전역 지연 초기화를 켜도 임차는 부팅 때 한다")
    fun leaseIsEagerEvenWithLazyInitialization() {
        boot("platform.identifier.service-id=7", "spring.main.lazy-initialization=true").use {
            assertEquals(112L, nodeIdOfGeneratedId())
            assertTrue(store.ownerOf(7, 0) != null)
        }
    }

    @Test
    @DisplayName("환경 후처리 뒤 임차 전에는 id 를 만들 수 없다 — 조용히 노드 0 을 받지 않고 바로 실패한다")
    fun generationFailsFastBeforeLease() {
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(
            SystemEnvironmentPropertySource("test", mapOf<String, Any>("PLATFORM_IDENTIFIER_SERVICE_ID" to "9"))
        )
        TsidNodeIdEnvironmentPostProcessor(DeferredLogFactory { it.get() })
            .postProcessEnvironment(environment, SpringApplication())

        val failure = assertThrows(IdentifierUnavailableException::class.java) { TsidGenerator.generate() }
        assertTrue(failure.message!!.contains("임차"), failure.message)
        // 노드 번호를 명시하는 생성은 임차와 무관하다.
        TsidGenerator.generate(1L)
    }

    @Test
    @DisplayName("17번째 인스턴스는 기동에 실패한다")
    fun bootFailsWhenAllSlotsAreTaken() {
        repeat(16) { store.tryAcquire(7, it, "owner-$it", "pod-$it", Duration.ofMinutes(5), Duration.ofSeconds(10)) }

        val failure = assertThrows(Throwable::class.java) {
            boot("platform.identifier.service-id=7", "platform.identifier.lease.acquire-timeout=200ms")
        }

        assertTrue(causeChain(failure).any { it.contains("최대 16 인스턴스") }, causeChain(failure).toString())
    }

    @Test
    @DisplayName("정상 종료하면 번호를 반납한다 — 이후에는 id 를 만들 수 없다")
    fun contextCloseReleasesTheLease() {
        val context = boot("platform.identifier.service-id=7", "platform.identifier.lease.reuse-delay=0s")
        val owner = store.ownerOf(7, 0)
        context.close()

        assertThrows(IdentifierUnavailableException::class.java) { TsidGenerator.generate() }
        assertTrue(store.tryAcquire(7, 0, "next", "next", Duration.ofMinutes(1), Duration.ZERO), "반납되지 않았다")
        assertNotEquals("next", owner)
    }

    // ---------- 갱신 ----------

    @Test
    @DisplayName("주기적으로 갱신한다 — ttl 이 여러 번 지나도 임차가 유지된다")
    fun heartbeatKeepsTheLease() {
        boot(
            "platform.identifier.service-id=7",
            "platform.identifier.lease.ttl=600ms",
            "platform.identifier.lease.heartbeat-interval=100ms",
            "platform.identifier.lease.reuse-delay=0s",
        ).use { context ->
            Thread.sleep(2_000)

            assertTrue(context.getBean(InstanceLeaseLifecycle::class.java).available)
            assertEquals(112L, nodeIdOfGeneratedId())
            assertFalse(store.tryAcquire(7, 0, "thief", "thief", Duration.ofMinutes(1), Duration.ZERO), "갱신이 안 돼 번호가 넘어갔다")
        }
    }

    @Test
    @DisplayName("갱신이 ttl 동안 실패하면 발급을 멈추고 준비 상태를 내린다 — 저장소가 돌아오면 재개한다")
    fun stopsAndResumesWithReadiness() {
        val readiness = CopyOnWriteArrayList<ReadinessState>()
        val listener = ApplicationListener<AvailabilityChangeEvent<*>> { event ->
            (event.state as? ReadinessState)?.let { readiness += it }
        }
        boot(
            "platform.identifier.service-id=7",
            "platform.identifier.lease.ttl=600ms",
            "platform.identifier.lease.heartbeat-interval=100ms",
            "platform.identifier.lease.reuse-delay=0s",
            listeners = listOf(listener),
        ).use { context ->
            val lifecycle = context.getBean(InstanceLeaseLifecycle::class.java)
            assertEquals(listOf(ReadinessState.ACCEPTING_TRAFFIC), readiness.toList())

            store.failing = true
            await { !lifecycle.available }
            assertThrows(IdentifierUnavailableException::class.java) { TsidGenerator.generate() }
            await { readiness.lastOrNull() == ReadinessState.REFUSING_TRAFFIC }

            store.failing = false
            await { lifecycle.available }
            assertEquals(112L, nodeIdOfGeneratedId())
            await { readiness.lastOrNull() == ReadinessState.ACCEPTING_TRAFFIC }
        }
    }

    // ---------- 임차하지 않는 경우 ----------

    @Test
    @DisplayName("instance-id 를 직접 주면 그 값으로 고정하고 임차하지 않는다 — 로컬·테스트용 재정의")
    fun explicitInstanceIdSkipsLease() {
        boot("platform.identifier.service-id=7", "platform.identifier.instance-id=5").use { context ->
            assertEquals(117L, nodeIdOfGeneratedId())
            assertFalse(context.containsBean(InstanceLeaseBootstrap.BEAN_NAME))
            assertEquals(0L, store.calls.get(), "저장소를 건드렸다")
        }
    }

    @Test
    @DisplayName("lease.enabled=false 면 임차 없이 인스턴스 0 으로 돈다")
    fun disabledLeaseUsesInstanceZero() {
        boot("platform.identifier.service-id=7", "platform.identifier.lease.enabled=false").use { context ->
            assertEquals(112L, nodeIdOfGeneratedId())
            assertFalse(context.containsBean(InstanceLeaseBootstrap.BEAN_NAME))
            assertEquals(0L, store.calls.get())
        }
    }

    @Test
    @DisplayName("저장소가 하나도 없으면 인스턴스 0 으로 돈다 — 인프라 없는 로컬 실행")
    fun fallsBackToInstanceZeroWithoutStore() {
        boot("platform.identifier.service-id=7", beans = emptyMap()).use {
            assertEquals(112L, nodeIdOfGeneratedId())
        }
    }

    @Test
    @DisplayName("lease.required=true 면 저장소가 없을 때 기동에 실패한다 — 조용히 인스턴스 0 으로 돌지 않는다")
    fun requiredLeaseFailsWithoutStore() {
        val failure = assertThrows(Throwable::class.java) {
            boot("platform.identifier.service-id=7", "platform.identifier.lease.required=true", beans = emptyMap())
        }
        assertTrue(causeChain(failure).any { it.contains("임차할 저장소가 없다") }, causeChain(failure).toString())
    }

    @Test
    @DisplayName("lease.store 를 지정했는데 그 저장소가 없으면 기동에 실패한다")
    fun explicitStoreKindMustExist() {
        val missing = assertThrows(Throwable::class.java) {
            boot("platform.identifier.service-id=7", "platform.identifier.lease.store=jdbc", beans = emptyMap())
        }
        assertTrue(causeChain(missing).any { it.contains("lease.store=jdbc") }, causeChain(missing).toString())

        val unknown = assertThrows(Throwable::class.java) {
            boot("platform.identifier.service-id=7", "platform.identifier.lease.store=zookeeper", beans = emptyMap())
        }
        assertTrue(causeChain(unknown).any { it.contains("zookeeper") }, causeChain(unknown).toString())
    }

    @Test
    @DisplayName("잘못된 임차 설정은 기동에 실패한다")
    fun invalidLeaseOptionsFailStartup() {
        val failure = assertThrows(Throwable::class.java) {
            boot("platform.identifier.service-id=7", "platform.identifier.lease.ttl=abc")
        }
        assertTrue(causeChain(failure).any { it.contains("platform.identifier.lease.ttl") }, causeChain(failure).toString())
    }

    // ---------- 저장소 자동 선택 (실제 PostgreSQL) ----------

    @Test
    @DisplayName("DataSource 가 PostgreSQL 이면 표를 만들고 거기서 임차한다 — 서비스 설정 없이")
    fun autoDetectsPostgresDataSource() {
        val host = System.getenv("IDENTIFIER_LEASE_PG_HOST") ?: "192.168.0.12"
        val port = System.getenv("IDENTIFIER_LEASE_PG_PORT") ?: "5432"
        val user = System.getenv("IDENTIFIER_LEASE_PG_USER") ?: "postgres"
        val password = System.getenv("IDENTIFIER_LEASE_PG_PASSWORD") ?: "postgres"
        val testDb = "whiteprint_identifier_lease_boot_test"
        val admin = runCatching {
            DriverManager.setLoginTimeout(3)
            DriverManager.getConnection("jdbc:postgresql://$host:$port/postgres", user, password)
        }.getOrNull()
        assumeTrue(admin != null, "로컬 Postgres($host:$port) 접속 불가 — 검증 skip")

        admin!!.use { connection ->
            connection.createStatement().use {
                it.execute("DROP DATABASE IF EXISTS $testDb")
                it.execute("CREATE DATABASE $testDb")
            }
            fun dataSource() = HikariDataSource().apply {
                jdbcUrl = "jdbc:postgresql://$host:$port/$testDb"
                username = user
                this.password = password
                maximumPoolSize = 3
                isAutoCommit = false // Episode 서비스와 같은 풀 설정
            }
            val firstPool = dataSource()
            val secondPool = dataSource()
            try {
                boot("platform.identifier.service-id=7", beans = mapOf<String, Any>("dataSource" to firstPool as DataSource)).use {
                    assertEquals(112L, nodeIdOfGeneratedId())
                    boot("platform.identifier.service-id=7", beans = mapOf<String, Any>("dataSource" to secondPool as DataSource)).use {
                        assertEquals(113L, nodeIdOfGeneratedId())
                    }
                }
                // 커밋돼 있어야 다른 커넥션에서 보인다. 두 행 모두 반납(만료)된 상태다.
                DriverManager.getConnection("jdbc:postgresql://$host:$port/$testDb", user, password).use { check ->
                    check.createStatement().use { statement ->
                        statement.executeQuery(
                            "SELECT count(*), count(*) FILTER (WHERE expires_at <= clock_timestamp()) " +
                                "FROM identifier_instance_lease WHERE service_id = 7"
                        ).use { rows ->
                            rows.next()
                            assertEquals(2, rows.getInt(1))
                            assertEquals(2, rows.getInt(2))
                        }
                    }
                }
            } finally {
                firstPool.close()
                secondPool.close()
                connection.createStatement().use { it.execute("DROP DATABASE IF EXISTS $testDb") }
            }
        }
    }
}
