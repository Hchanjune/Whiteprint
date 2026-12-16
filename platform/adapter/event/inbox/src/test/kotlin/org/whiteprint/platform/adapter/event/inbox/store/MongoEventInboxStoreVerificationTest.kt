package org.whiteprint.platform.adapter.event.inbox.store

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.mockito.Mockito
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory
import org.whiteprint.platform.adapter.event.inbox.configuration.mongo.consumer.MongoEventInboxStore
import org.whiteprint.platform.adapter.event.inbox.configuration.mongo.document.EventInboxDocument
import org.whiteprint.platform.adapter.event.inbox.configuration.mongo.repository.MongoEventInboxRepository
import org.whiteprint.platform.core.messaging.inbox.EventInbox
import org.whiteprint.platform.core.messaging.inbox.EventInboxStore

/**
 * [EventInboxStoreContract] — 실제 [MongoEventInboxStore] 를 로컬 Mongo 의 전용 DB 로 검증한다.
 *
 * 접속 실패 시 skip. override: INBOX_PO_MONGO_HOST / _PORT / _USER / _PASSWORD
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoEventInboxStoreVerificationTest : EventInboxStoreContract() {

    private val host = System.getenv("INBOX_PO_MONGO_HOST") ?: "192.168.0.12"
    private val port = System.getenv("INBOX_PO_MONGO_PORT") ?: "27017"
    private val user = System.getenv("INBOX_PO_MONGO_USER") ?: "mongo"
    private val password = System.getenv("INBOX_PO_MONGO_PASSWORD") ?: "mongo"
    private val testDb = "whiteprint_inbox_store_test"

    private var available = false
    private lateinit var mongoClient: MongoClient
    private lateinit var template: MongoTemplate
    override lateinit var store: EventInboxStore

    @BeforeAll
    fun setUp() {
        available = runCatching {
            mongoClient = MongoClients.create(
                "mongodb://$user:$password@$host:$port/?authSource=admin&serverSelectionTimeoutMS=3000"
            )
            mongoClient.getDatabase(testDb).runCommand(Document("ping", 1))
            template = MongoTemplate(SimpleMongoClientDatabaseFactory(mongoClient, testDb))
            store = MongoEventInboxStore(
                repository = Mockito.mock(MongoEventInboxRepository::class.java),
                mongoTemplate = template,
            )
        }.isSuccess
    }

    @AfterAll
    fun tearDown() {
        if (!available) return
        runCatching {
            mongoClient.getDatabase(testDb).drop()
            mongoClient.close()
        }
    }

    @BeforeEach
    fun requireMongo() {
        assumeTrue(available, "로컬 Mongo($host:$port) 접속 불가 — 검증 skip")
    }

    override fun find(eventId: Long): EventInbox? = template.findById(eventId, EventInboxDocument::class.java)

}
