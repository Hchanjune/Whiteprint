package org.whiteprint.platform.adapter.identifier.lease

import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager

/**
 * [InstanceLeaseStoreContract] — 실제 [JdbcInstanceLeaseStore] 를 로컬 PostgreSQL 의 전용 DB 로 검증한다.
 *
 * 풀은 Episode 서비스와 같은 `auto-commit: false` 로 둔다 — 임차 문장이 커밋되지 않은 채 남으면 이 테스트가 깨진다.
 * 접속 실패 시 skip. override: IDENTIFIER_LEASE_PG_HOST / _PORT / _USER / _PASSWORD
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JdbcInstanceLeaseStoreVerificationTest : InstanceLeaseStoreContract() {

    private val host = System.getenv("IDENTIFIER_LEASE_PG_HOST") ?: "192.168.0.12"
    private val port = System.getenv("IDENTIFIER_LEASE_PG_PORT") ?: "5432"
    private val user = System.getenv("IDENTIFIER_LEASE_PG_USER") ?: "postgres"
    private val password = System.getenv("IDENTIFIER_LEASE_PG_PASSWORD") ?: "postgres"
    private val testDb = "whiteprint_identifier_lease_test"

    private var available = false
    private var unavailableBecause: Throwable? = null
    private lateinit var dataSource: HikariDataSource
    override lateinit var store: InstanceLeaseStore

    @BeforeAll
    fun setUp() {
        available = runCatching {
            DriverManager.setLoginTimeout(3)
            DriverManager.getConnection("jdbc:postgresql://$host:$port/postgres", user, password).use { admin ->
                admin.createStatement().use {
                    it.execute("DROP DATABASE IF EXISTS $testDb")
                    it.execute("CREATE DATABASE $testDb")
                }
            }
            dataSource = HikariDataSource().apply {
                jdbcUrl = "jdbc:postgresql://$host:$port/$testDb"
                username = user
                this.password = this@JdbcInstanceLeaseStoreVerificationTest.password
                maximumPoolSize = 20
                isAutoCommit = false
            }
            store = JdbcInstanceLeaseStore(dataSource).also { it.initializeSchema() }
        }.onFailure { unavailableBecause = it }.isSuccess
    }

    @AfterAll
    fun tearDown() {
        if (!available) return
        runCatching { dataSource.close() }
        runCatching {
            DriverManager.getConnection("jdbc:postgresql://$host:$port/postgres", user, password).use { admin ->
                admin.createStatement().use { it.execute("DROP DATABASE IF EXISTS $testDb") }
            }
        }
    }

    @BeforeEach
    fun requirePostgres() {
        assumeTrue(available, "로컬 Postgres($host:$port) 접속 불가 — 검증 skip ($unavailableBecause / ${unavailableBecause?.cause} / ${unavailableBecause?.cause?.suppressed?.firstOrNull()})")
    }

    @Test
    @DisplayName("스키마 초기화는 여러 번·동시에 해도 된다 — 인스턴스들이 한꺼번에 뜨는 경우")
    fun schemaInitializationIsIdempotent() {
        val threads = (1..8).map { Thread { JdbcInstanceLeaseStore(dataSource).initializeSchema() } }
        val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        threads.forEach { it.setUncaughtExceptionHandler { _, e -> failures += e }; it.start() }
        threads.forEach { it.join() }
        assertEquals(emptyList<Throwable>(), failures)
    }

    @Test
    @DisplayName("표가 없고 만들 수도 없으면 SQL 위치를 알려 주며 실패한다")
    fun missingTableFailsWithGuidance() {
        // 스키마가 없는 이름이라 CREATE 도 실패한다(DDL 권한이 없는 운영 계정과 같은 결과).
        val failure = runCatching { JdbcInstanceLeaseStore(dataSource, "no_such_schema.lease").initializeSchema() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure.message!!.contains("identifierInstanceLease.sql"), "$failure")
    }

    @Test
    @DisplayName("표 이름에는 식별자 문자만 허용한다")
    fun rejectsUnsafeTableName() {
        val failure = runCatching { JdbcInstanceLeaseStore(dataSource, "lease; DROP TABLE x") }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException, "$failure")
    }

    @Test
    @DisplayName("배포용 SQL 파일과 자동 생성 정의가 같다")
    fun shippedSqlMatchesAutoCreatedDefinition() {
        fun normalize(sql: String) = sql.lines().map { it.substringBefore("--").trim() }.filter { it.isNotEmpty() }
            .joinToString(" ").replace(Regex("\\s+"), " ").removeSuffix(";").trim()

        val shipped = javaClass.getResource("/jdbc/identifierInstanceLease.sql")!!.readText()
        assertEquals(normalize(JdbcInstanceLeaseStore.createTableSql(JdbcInstanceLeaseStore.DEFAULT_TABLE)), normalize(shipped))
    }
}
