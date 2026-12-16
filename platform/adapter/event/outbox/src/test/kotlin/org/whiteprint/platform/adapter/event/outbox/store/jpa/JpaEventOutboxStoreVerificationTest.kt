package org.whiteprint.platform.adapter.event.outbox.store.jpa

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIf
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.repository.JpaEventOutboxRepository
import org.whiteprint.platform.adapter.event.outbox.store.EventOutboxStoreContract
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import java.sql.DriverManager

/**
 * [EventOutboxStoreContract] — 아웃박스 자동 구성이 만든 JPA 스토어를 로컬 Postgres 의 전용 DB 로 검증한다.
 * 테이블은 서비스에 배포하는 템플릿(`jpa/eventOutbox.sql`) 그대로 만든다.
 *
 * 접속 실패 시 skip. override: OUTBOX_PG_HOST / OUTBOX_PG_PORT / OUTBOX_PG_USER / OUTBOX_PG_PASSWORD
 */
@EnabledIf("postgresAvailable")
@SpringBootTest(
    properties = [
        "spring.application.name=outbox-store-test",
        "spring.main.web-application-type=none",
        "adapter.event.outbox.infrastructure-implementation=jpa",
        "spring.jpa.hibernate.ddl-auto=validate",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JpaEventOutboxStoreVerificationTest @Autowired constructor(
    override val store: EventOutboxStore,
    private val repository: JpaEventOutboxRepository,
    private val transactionTemplate: TransactionTemplate,
) : EventOutboxStoreContract() {

    companion object {
        private val host = System.getenv("OUTBOX_PG_HOST") ?: "192.168.0.12"
        private val port = System.getenv("OUTBOX_PG_PORT") ?: "5432"
        private val user = System.getenv("OUTBOX_PG_USER") ?: "postgres"
        private val password = System.getenv("OUTBOX_PG_PASSWORD") ?: "postgres"
        private const val TEST_DB = "whiteprint_outbox_store_test"

        private val adminUrl = "jdbc:postgresql://$host:$port/postgres"
        private val testUrl = "jdbc:postgresql://$host:$port/$TEST_DB"

        private val available: Boolean by lazy {
            runCatching {
                DriverManager.setLoginTimeout(3)
                DriverManager.getConnection(adminUrl, user, password).use { admin ->
                    admin.createStatement().use {
                        it.execute("DROP DATABASE IF EXISTS $TEST_DB WITH (FORCE)")
                        it.execute("CREATE DATABASE $TEST_DB")
                    }
                }
                DriverManager.getConnection(testUrl, user, password).use { connection ->
                    connection.createStatement().use { statement ->
                        ClassPathResource("jpa/eventOutbox.sql").inputStream.bufferedReader().readLines()
                            .filterNot { it.trimStart().startsWith("--") }
                            .joinToString("\n")
                            .split(";")
                            .filter { it.isNotBlank() }
                            .forEach { statement.execute(it) }
                    }
                }
            }.isSuccess
        }

        @JvmStatic
        fun postgresAvailable(): Boolean = available

        @JvmStatic
        @DynamicPropertySource
        fun datasource(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { testUrl }
            registry.add("spring.datasource.username") { user }
            registry.add("spring.datasource.password") { password }
        }
    }

    @BeforeEach
    fun clear() {
        repository.deleteAllInBatch()
    }

    /** 스토어의 save 는 호출자의 트랜잭션을 요구한다(도메인 변경과 한 트랜잭션). */
    override fun save(outbox: EventOutbox) {
        transactionTemplate.executeWithoutResult { store.save(outbox) }
    }

    override fun find(eventId: Long): EventOutbox? = repository.findById(eventId).orElse(null)

}
