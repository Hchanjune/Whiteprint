package org.whiteprint.platform.adapter.event.inbox.store.jpa

import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIf
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.whiteprint.platform.adapter.event.inbox.store.EventInboxStoreContract
import org.whiteprint.platform.core.messaging.inbox.EventInbox
import org.whiteprint.platform.core.messaging.inbox.EventInboxStore
import java.sql.DriverManager

/**
 * [EventInboxStoreContract] — 인박스 자동 구성이 만든 JPA 스토어를 로컬 Postgres 의 전용 DB 로 검증한다.
 * 테이블은 서비스에 배포하는 템플릿(`jpa/eventInbox.sql`) 그대로 만든다.
 *
 * 접속 실패 시 skip. override: INBOX_PO_HOST / INBOX_PO_PORT / INBOX_PO_USER / INBOX_PO_PASSWORD
 */
@EnabledIf("postgresAvailable")
@SpringBootTest(
    properties = [
        "spring.application.name=inbox-store-test",
        "spring.main.web-application-type=none",
        "adapter.event.inbox.infrastructure-implementation=jpa",
        "spring.jpa.hibernate.ddl-auto=validate",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JpaEventInboxStoreVerificationTest @Autowired constructor(
    override val store: EventInboxStore,
) : EventInboxStoreContract() {

    companion object {
        private val host = System.getenv("INBOX_PO_HOST") ?: "192.168.0.12"
        private val port = System.getenv("INBOX_PO_PORT") ?: "5432"
        private val user = System.getenv("INBOX_PO_USER") ?: "postgres"
        private val password = System.getenv("INBOX_PO_PASSWORD") ?: "postgres"
        private const val TEST_DB = "whiteprint_inbox_store_test"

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
                        ClassPathResource("jpa/eventInbox.sql").inputStream.bufferedReader().readLines()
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

    override fun find(eventId: Long): EventInbox? = store.findById(eventId)

}
