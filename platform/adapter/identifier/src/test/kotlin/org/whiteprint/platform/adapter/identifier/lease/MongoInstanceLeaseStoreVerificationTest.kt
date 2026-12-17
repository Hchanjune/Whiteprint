package org.whiteprint.platform.adapter.identifier.lease

import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.ReactiveMongoTemplate
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory
import org.springframework.data.mongodb.core.SimpleReactiveMongoDatabaseFactory
import reactor.core.publisher.Mono
import java.time.Duration

private val mongoHost = System.getenv("IDENTIFIER_LEASE_MONGO_HOST") ?: "192.168.0.12"
private val mongoPort = System.getenv("IDENTIFIER_LEASE_MONGO_PORT") ?: "27017"
private val mongoUser = System.getenv("IDENTIFIER_LEASE_MONGO_USER") ?: "mongo"
private val mongoPassword = System.getenv("IDENTIFIER_LEASE_MONGO_PASSWORD") ?: "mongo"
private val mongoUri = "mongodb://$mongoUser:$mongoPassword@$mongoHost:$mongoPort/?authSource=admin&serverSelectionTimeoutMS=3000"

/**
 * [InstanceLeaseStoreContract] — 실제 [MongoInstanceLeaseStore](리액티브 드라이버)를 로컬 Mongo 의 전용 DB 로 검증한다.
 *
 * 접속 실패 시 skip. override: IDENTIFIER_LEASE_MONGO_HOST / _PORT / _USER / _PASSWORD
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReactiveMongoInstanceLeaseStoreVerificationTest : InstanceLeaseStoreContract() {

    private val testDb = "whiteprint_identifier_lease_reactive_test"
    private var available = false
    private var unavailableBecause: Throwable? = null
    private lateinit var client: com.mongodb.reactivestreams.client.MongoClient
    override lateinit var store: InstanceLeaseStore

    @BeforeAll
    fun setUp() {
        available = runCatching {
            client = com.mongodb.reactivestreams.client.MongoClients.create(mongoUri)
            Mono.from(client.getDatabase(testDb).drop()).block(Duration.ofSeconds(5))
            Mono.from(client.getDatabase(testDb).runCommand(Document("ping", 1))).block(Duration.ofSeconds(5))
            store = MongoInstanceLeaseStore.of(ReactiveMongoTemplate(SimpleReactiveMongoDatabaseFactory(client, testDb)))
        }.onFailure { unavailableBecause = it }.isSuccess
    }

    @AfterAll
    fun tearDown() {
        if (!available) return
        runCatching {
            Mono.from(client.getDatabase(testDb).drop()).block(Duration.ofSeconds(5))
            client.close()
        }
    }

    @BeforeEach
    fun requireMongo() {
        assumeTrue(available, "로컬 Mongo($mongoHost:$mongoPort) 접속 불가 — 검증 skip ($unavailableBecause)")
    }
}

/** 같은 계약 — 동기 드라이버([MongoTemplate]). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoInstanceLeaseStoreVerificationTest : InstanceLeaseStoreContract() {

    private val testDb = "whiteprint_identifier_lease_test"
    private var available = false
    private var unavailableBecause: Throwable? = null
    private lateinit var client: com.mongodb.client.MongoClient
    override lateinit var store: InstanceLeaseStore

    @BeforeAll
    fun setUp() {
        available = runCatching {
            client = com.mongodb.client.MongoClients.create(mongoUri)
            client.getDatabase(testDb).drop()
            client.getDatabase(testDb).runCommand(Document("ping", 1))
            store = MongoInstanceLeaseStore.of(MongoTemplate(SimpleMongoClientDatabaseFactory(client, testDb)))
        }.onFailure { unavailableBecause = it }.isSuccess
    }

    @AfterAll
    fun tearDown() {
        if (!available) return
        runCatching {
            client.getDatabase(testDb).drop()
            client.close()
        }
    }

    @BeforeEach
    fun requireMongo() {
        assumeTrue(available, "로컬 Mongo($mongoHost:$mongoPort) 접속 불가 — 검증 skip ($unavailableBecause)")
    }
}
