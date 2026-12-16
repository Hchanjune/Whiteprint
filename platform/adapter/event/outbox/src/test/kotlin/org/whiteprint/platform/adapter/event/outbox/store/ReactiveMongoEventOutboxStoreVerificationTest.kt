package org.whiteprint.platform.adapter.event.outbox.store

import com.mongodb.reactivestreams.client.MongoClient
import com.mongodb.reactivestreams.client.MongoClients
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.springframework.data.mongodb.core.ReactiveMongoTemplate
import org.springframework.data.mongodb.core.SimpleReactiveMongoDatabaseFactory
import org.springframework.data.mongodb.core.query.Query
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.document.EventOutboxDocument
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.producer.ReactiveMongoEventOutboxStore
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import reactor.core.publisher.Mono
import java.time.Duration

/**
 * [EventOutboxStoreContract] — 실제 [ReactiveMongoEventOutboxStore] 를 로컬 Mongo 의 전용 DB 로 검증한다.
 *
 * 접속 실패 시 skip. override: OUTBOX_MONGO_HOST / _PORT / _USER / _PASSWORD
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReactiveMongoEventOutboxStoreVerificationTest : EventOutboxStoreContract() {

    private val host = System.getenv("OUTBOX_MONGO_HOST") ?: "192.168.0.12"
    private val port = System.getenv("OUTBOX_MONGO_PORT") ?: "27017"
    private val user = System.getenv("OUTBOX_MONGO_USER") ?: "mongo"
    private val password = System.getenv("OUTBOX_MONGO_PASSWORD") ?: "mongo"
    private val testDb = "whiteprint_outbox_reactive_store_test"

    private var available = false
    private lateinit var mongoClient: MongoClient
    private lateinit var template: ReactiveMongoTemplate
    override lateinit var store: EventOutboxStore

    @BeforeAll
    fun setUp() {
        available = runCatching {
            mongoClient = MongoClients.create(
                "mongodb://$user:$password@$host:$port/?authSource=admin&serverSelectionTimeoutMS=3000"
            )
            Mono.from(mongoClient.getDatabase(testDb).runCommand(Document("ping", 1))).block(Duration.ofSeconds(5))
            template = ReactiveMongoTemplate(SimpleReactiveMongoDatabaseFactory(mongoClient, testDb))
            store = ReactiveMongoEventOutboxStore(template)
        }.isSuccess
    }

    @AfterAll
    fun tearDown() {
        if (!available) return
        runCatching {
            Mono.from(mongoClient.getDatabase(testDb).drop()).block(Duration.ofSeconds(5))
            mongoClient.close()
        }
    }

    @BeforeEach
    fun clear() {
        assumeTrue(available, "로컬 Mongo($host:$port) 접속 불가 — 검증 skip")
        template.remove(Query(), EventOutboxDocument::class.java).block(Duration.ofSeconds(5))
    }

    override fun find(eventId: Long): EventOutbox? =
        template.findById(eventId, EventOutboxDocument::class.java).block(Duration.ofSeconds(5))

}
