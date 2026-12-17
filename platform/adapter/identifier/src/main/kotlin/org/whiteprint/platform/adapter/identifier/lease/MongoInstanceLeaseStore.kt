package org.whiteprint.platform.adapter.identifier.lease

import com.mongodb.MongoException
import com.mongodb.client.model.UpdateOptions
import org.bson.Document
import org.bson.conversions.Bson
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.ReactiveMongoTemplate
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Duration

/**
 * MongoDB 임차 저장소. 서비스가 이미 쓰는 자기 DB 에 컬렉션 하나를 둔다(문서 최대 16개, `_id = "서비스:슬롯"`).
 *
 * - 획득은 `updateOne(upsert)` 한 번이다. 필터가 "`만료 + reuseDelay` 가 지났다" 를 요구하므로, 아직 살아 있는 슬롯은
 *   필터에 안 맞아 **삽입으로 넘어가고 `_id` 중복(E11000)으로 실패**한다 — 그게 "이미 주인이 있다" 는 신호다.
 * - 시각은 전부 서버의 `$$NOW` 다(파이프라인 업데이트, MongoDB 4.2+) — 파드 시계는 비교에 들어가지 않는다.
 * - 컬렉션은 처음 쓸 때 저절로 생기고 인덱스는 `_id` 뿐이라 따로 만들 것이 없다.
 *
 * 드라이버 호출은 [Operations] 뒤에 둔다 — 동기/리액티브 드라이버가 같은 명령을 다른 모양으로 노출하기 때문이다.
 * 리액티브 쪽은 `block()` 한다: 부팅 스레드와 임차 전용 스레드에서만 불리므로 이벤트 루프를 막지 않는다.
 */
class MongoInstanceLeaseStore(
    private val operations: Operations,
    collectionName: String = DEFAULT_COLLECTION,
) : InstanceLeaseStore {

    interface Operations {
        /** @return 일치했거나 새로 삽입했으면 true */
        fun updateOne(filter: Bson, pipeline: List<Bson>, upsert: Boolean): Boolean
        fun aggregate(pipeline: List<Bson>): List<Document>
    }

    override val description: String = "mongodb:$collectionName"

    override fun tryAcquire(serviceId: Int, slot: Int, owner: String, holder: String, ttl: Duration, reuseDelay: Duration): Boolean {
        val filter = Document("_id", id(serviceId, slot))
            .append("\$expr", Document("\$lte", listOf(Document("\$add", listOf("\$expiresAt", reuseDelay.toMillis())), NOW)))
        val set = Document("serviceId", serviceId)
            .append("instanceId", slot)
            // 파이프라인에서는 "$" 로 시작하는 문자열이 필드 경로로 읽힌다 — 값은 $literal 로 감싼다.
            .append("owner", Document("\$literal", owner))
            .append("holder", Document("\$literal", holder))
            .append("acquiredAt", NOW)
            .append("renewedAt", NOW)
            .append("expiresAt", Document("\$add", listOf(NOW, ttl.toMillis())))
        return try {
            operations.updateOne(filter, listOf(Document("\$set", set)), upsert = true)
        } catch (e: MongoException) {
            if (e.code == DUPLICATE_KEY) false else throw e
        }
    }

    override fun renew(serviceId: Int, slot: Int, owner: String, ttl: Duration, reuseDelay: Duration): Boolean {
        val set = Document("renewedAt", NOW).append("expiresAt", Document("\$add", listOf(NOW, ttl.toMillis())))
        return operations.updateOne(owned(serviceId, slot, owner), listOf(Document("\$set", set)), upsert = false)
    }

    override fun release(serviceId: Int, slot: Int, owner: String, reuseDelay: Duration) {
        val set = Document("expiresAt", Document("\$min", listOf("\$expiresAt", NOW)))
        operations.updateOne(owned(serviceId, slot, owner), listOf(Document("\$set", set)), upsert = false)
    }

    override fun snapshot(serviceId: Int, reuseDelay: Duration): List<InstanceLeaseStore.SlotState> =
        operations.aggregate(
            listOf(
                Document("\$match", Document("serviceId", serviceId)),
                Document(
                    "\$project",
                    Document("instanceId", 1).append("holder", 1)
                        .append("remainingMillis", Document("\$subtract", listOf("\$expiresAt", NOW))),
                ),
            )
        ).map {
            InstanceLeaseStore.SlotState(
                slot = (it["instanceId"] as Number).toInt(),
                holder = it.getString("holder") ?: "",
                remainingMillis = (it["remainingMillis"] as Number).toLong(),
            )
        }

    private fun owned(serviceId: Int, slot: Int, owner: String) = Document("_id", id(serviceId, slot)).append("owner", owner)

    private fun id(serviceId: Int, slot: Int) = "$serviceId:$slot"

    companion object {
        const val DEFAULT_COLLECTION = "identifier_instance_lease"
        private const val NOW = "\$\$NOW"
        private const val DUPLICATE_KEY = 11000
        private val TIMEOUT: Duration = Duration.ofSeconds(10)

        fun of(template: MongoTemplate, collectionName: String = DEFAULT_COLLECTION): MongoInstanceLeaseStore =
            MongoInstanceLeaseStore(
                object : Operations {
                    private fun collection() = template.getCollection(collectionName)
                    override fun updateOne(filter: Bson, pipeline: List<Bson>, upsert: Boolean): Boolean {
                        val result = collection().updateOne(filter, pipeline, UpdateOptions().upsert(upsert))
                        return result.matchedCount > 0 || result.upsertedId != null
                    }

                    override fun aggregate(pipeline: List<Bson>): List<Document> =
                        collection().aggregate(pipeline).into(ArrayList())
                },
                collectionName,
            )

        fun of(template: ReactiveMongoTemplate, collectionName: String = DEFAULT_COLLECTION): MongoInstanceLeaseStore =
            MongoInstanceLeaseStore(
                object : Operations {
                    private fun collection() = template.getCollection(collectionName)
                    override fun updateOne(filter: Bson, pipeline: List<Bson>, upsert: Boolean): Boolean {
                        val result = collection()
                            .flatMap { Mono.from(it.updateOne(filter, pipeline, UpdateOptions().upsert(upsert))) }
                            .block(TIMEOUT) ?: error("Mongo updateOne 이 결과 없이 끝났다.")
                        return result.matchedCount > 0 || result.upsertedId != null
                    }

                    override fun aggregate(pipeline: List<Bson>): List<Document> =
                        collection()
                            .flatMapMany { Flux.from(it.aggregate(pipeline)) }
                            .collectList()
                            .block(TIMEOUT) ?: emptyList()
                },
                collectionName,
            )
    }
}
