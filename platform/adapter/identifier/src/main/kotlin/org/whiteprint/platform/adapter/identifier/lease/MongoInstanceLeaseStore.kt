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
 * - 획득은 `updateOne(upsert)` **한 번**이다(문서 하나에 대한 갱신이라 원자적이다). 파이프라인 안에서
 *   "문서가 새것이거나 `만료 + reuseDelay` 가 지났는가" 를 판단해, 맞을 때만 주인을 바꾸고 아니면 모든 필드를 그대로 둔다.
 *   바뀐 것이 있으면(또는 새로 삽입됐으면) 획득이다. 조건을 필터에 두지 않는 이유는 MongoDB 가 upsert 필터에
 *   `$expr` 을 허용하지 않기 때문이다. 동시에 삽입하다 진 쪽은 `_id` 중복(E11000)을 받는데, 그것도 "이미 주인이 있다" 다.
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
        fun updateOne(filter: Bson, pipeline: List<Bson>, upsert: Boolean): Outcome
        fun aggregate(pipeline: List<Bson>): List<Document>
    }

    /**
     * @param matched 필터에 맞는 문서가 있었다
     * @param changed 문서가 실제로 바뀌었거나 새로 삽입됐다
     */
    data class Outcome(val matched: Boolean, val changed: Boolean)

    override val description: String = "mongodb:$collectionName"

    override fun tryAcquire(serviceId: Int, slot: Int, owner: String, holder: String, ttl: Duration, reuseDelay: Duration): Boolean {
        // 새 문서(expiresAt 없음)이거나 만료 + reuseDelay 가 지났을 때만 참.
        val takeable = Document(
            "\$or",
            listOf(
                Document("\$eq", listOf(Document("\$type", "\$expiresAt"), "missing")),
                Document("\$lte", listOf(Document("\$add", listOf("\$expiresAt", reuseDelay.toMillis())), NOW)),
            ),
        )
        fun ifTakeable(value: Any, field: String) = Document("\$cond", listOf("\$$TAKE", value, "\$$field"))
        val set = Document("serviceId", serviceId)
            .append("instanceId", slot)
            // 파이프라인에서는 "$" 로 시작하는 문자열이 필드 경로로 읽힌다 — 값은 $literal 로 감싼다.
            .append("owner", ifTakeable(Document("\$literal", owner), "owner"))
            .append("holder", ifTakeable(Document("\$literal", holder), "holder"))
            .append("acquiredAt", ifTakeable(NOW, "acquiredAt"))
            .append("renewedAt", ifTakeable(NOW, "renewedAt"))
            .append("expiresAt", ifTakeable(Document("\$add", listOf(NOW, ttl.toMillis())), "expiresAt"))
        val pipeline = listOf(
            Document("\$set", Document(TAKE, takeable)),
            Document("\$set", set),
            Document("\$unset", TAKE),
        )
        return try {
            operations.updateOne(Document("_id", id(serviceId, slot)), pipeline, upsert = true).changed
        } catch (e: MongoException) {
            if (e.code == DUPLICATE_KEY) false else throw e
        }
    }

    override fun renew(serviceId: Int, slot: Int, owner: String, ttl: Duration, reuseDelay: Duration): Boolean {
        val set = Document("renewedAt", NOW).append("expiresAt", Document("\$add", listOf(NOW, ttl.toMillis())))
        // 같은 밀리초에 두 번 갱신하면 바뀐 것이 없을 수 있다 — 주인 여부는 "일치했는가" 로 본다.
        return operations.updateOne(owned(serviceId, slot, owner), listOf(Document("\$set", set)), upsert = false).matched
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
        private const val TAKE = "_take"
        private const val DUPLICATE_KEY = 11000
        private val TIMEOUT: Duration = Duration.ofSeconds(10)

        fun of(template: MongoTemplate, collectionName: String = DEFAULT_COLLECTION): MongoInstanceLeaseStore =
            MongoInstanceLeaseStore(
                object : Operations {
                    private fun collection() = template.getCollection(collectionName)
                    override fun updateOne(filter: Bson, pipeline: List<Bson>, upsert: Boolean): Outcome {
                        val result = collection().updateOne(filter, pipeline, UpdateOptions().upsert(upsert))
                        return Outcome(result.matchedCount > 0, result.modifiedCount > 0 || result.upsertedId != null)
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
                    override fun updateOne(filter: Bson, pipeline: List<Bson>, upsert: Boolean): Outcome {
                        val result = collection()
                            .flatMap { Mono.from(it.updateOne(filter, pipeline, UpdateOptions().upsert(upsert))) }
                            .block(TIMEOUT) ?: error("Mongo updateOne 이 결과 없이 끝났다.")
                        return Outcome(result.matchedCount > 0, result.modifiedCount > 0 || result.upsertedId != null)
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
