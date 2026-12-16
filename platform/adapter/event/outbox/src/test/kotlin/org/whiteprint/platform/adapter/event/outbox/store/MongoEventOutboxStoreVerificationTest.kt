package org.whiteprint.platform.adapter.event.outbox.store

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.document.EventOutboxDocument
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.producer.MongoEventOutboxStore
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.repository.MongoEventOutboxRepository
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore

/**
 * [EventOutboxStoreContract] — 실제 [MongoEventOutboxStore] 를 로컬 Mongo 의 전용 DB 로 검증한다.
 *
 * 접속 실패 시 skip. override: OUTBOX_MONGO_HOST / _PORT / _USER / _PASSWORD
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoEventOutboxStoreVerificationTest : EventOutboxStoreContract() {

    private val host = System.getenv("OUTBOX_MONGO_HOST") ?: "192.168.0.12"
    private val port = System.getenv("OUTBOX_MONGO_PORT") ?: "27017"
    private val user = System.getenv("OUTBOX_MONGO_USER") ?: "mongo"
    private val password = System.getenv("OUTBOX_MONGO_PASSWORD") ?: "mongo"
    private val testDb = "whiteprint_outbox_store_test"

    private var available = false
    private lateinit var mongoClient: MongoClient
    private lateinit var template: MongoTemplate
    override lateinit var store: EventOutboxStore

    @BeforeAll
    fun setUp() {
        available = runCatching {
            mongoClient = MongoClients.create(
                "mongodb://$user:$password@$host:$port/?authSource=admin&serverSelectionTimeoutMS=3000"
            )
            mongoClient.getDatabase(testDb).runCommand(Document("ping", 1))
            template = MongoTemplate(SimpleMongoClientDatabaseFactory(mongoClient, testDb))
            store = MongoEventOutboxStore(
                repository = MongoRepositoryFactory(template).getRepository(MongoEventOutboxRepository::class.java),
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
    fun clear() {
        assumeTrue(available, "로컬 Mongo($host:$port) 접속 불가 — 검증 skip")
        template.remove(Query(), EventOutboxDocument::class.java)
    }

    override fun find(eventId: Long): EventOutbox? = template.findById(eventId, EventOutboxDocument::class.java)

}
