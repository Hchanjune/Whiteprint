package org.whiteprint.platform.adapter.event.outbox.configuration.mongo.producer

import io.github.hchanjune.omk.core.annotations.ManagedRepository
import org.springframework.data.mongodb.core.ReactiveMongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.document.EventOutboxDocument
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStatus
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import java.time.Instant
import java.util.UUID

@ManagedRepository
open class ReactiveMongoEventOutboxStore(
    private val reactiveMongoTemplate: ReactiveMongoTemplate,
) : EventOutboxStore {

    override fun save(outbox: EventOutbox): EventOutbox {
        reactiveMongoTemplate.save(EventOutboxDocument.from(outbox)).block()
        return outbox
    }

    override fun claimPending(limit: Int): List<EventOutbox> {
        val collection = reactiveMongoTemplate.getCollectionName(EventOutboxDocument::class.java)
        val headIds = reactiveMongoTemplate
            .aggregate(MongoOutboxClaim.orderedHeads(limit), collection, org.bson.Document::class.java)
            .map { (it["head_id"] as Number).toLong() }
            .collectList().block().orEmpty()
        val unorderedIds = reactiveMongoTemplate.find(MongoOutboxClaim.unorderedPending(limit), EventOutboxDocument::class.java)
            .map { it.eventId }
            .collectList().block().orEmpty()
        val ids = MongoOutboxClaim.pick(headIds, unorderedIds, limit)
        if (ids.isEmpty()) return emptyList()

        val token = UUID.randomUUID().toString()
        reactiveMongoTemplate.updateMulti(
            MongoOutboxClaim.claimQuery(ids),
            MongoOutboxClaim.claimUpdate(token, Instant.now()),
            EventOutboxDocument::class.java,
        ).block()
        return reactiveMongoTemplate.find(MongoOutboxClaim.claimedQuery(ids, token), EventOutboxDocument::class.java)
            .collectList().block().orEmpty()
    }

    override fun markPublished(eventId: Long) = updateStatus(eventId, EventOutboxStatus.PUBLISHED)

    override fun markFailed(eventId: Long) = updateStatus(eventId, EventOutboxStatus.FAILED)

    override fun markDead(eventId: Long) = updateStatus(eventId, EventOutboxStatus.DEAD)

    override fun markExhaustedDead(maxAttempts: Int): Int {
        val result = reactiveMongoTemplate.updateMulti(
            MongoOutboxClaim.exhaustedQuery(maxAttempts),
            Update().set("status", EventOutboxStatus.DEAD),
            EventOutboxDocument::class.java,
        ).block()
        return result?.modifiedCount?.toInt() ?: 0
    }

    override fun resetStaleProcessing(olderThan: Instant): Int {
        val result = reactiveMongoTemplate.updateMulti(
            Query(Criteria.where("status").`is`(EventOutboxStatus.PROCESSING)
                .and("last_attempted_at").lt(olderThan)),
            Update().set("status", EventOutboxStatus.PENDING),
            EventOutboxDocument::class.java,
        ).block()
        return result?.modifiedCount?.toInt() ?: 0
    }

    override fun requeueFailed(attemptCount: Int, attemptedBefore: Instant): Int {
        val result = reactiveMongoTemplate.updateMulti(
            Query(Criteria.where("status").`is`(EventOutboxStatus.FAILED)
                .and("attempt_count").`is`(attemptCount)
                .and("last_attempted_at").lt(attemptedBefore)),
            Update().set("status", EventOutboxStatus.PENDING),
            EventOutboxDocument::class.java,
        ).block()
        return result?.modifiedCount?.toInt() ?: 0
    }

    private fun updateStatus(eventId: Long, status: EventOutboxStatus) {
        reactiveMongoTemplate.updateFirst(
            Query(Criteria.where("_id").`is`(eventId)),
            Update().set("status", status),
            EventOutboxDocument::class.java,
        ).block()
    }

    override fun purgePublished(olderThan: Instant, limit: Int): Int {
        val ids = reactiveMongoTemplate.find(
            Query(Criteria.where("status").`is`(EventOutboxStatus.PUBLISHED).and("occurred_at").lt(olderThan)).limit(limit),
            EventOutboxDocument::class.java,
        ).map { it.eventId }.collectList().block()
        if (ids.isNullOrEmpty()) return 0
        val result = reactiveMongoTemplate.remove(Query(Criteria.where("_id").`in`(ids)), EventOutboxDocument::class.java).block()
        return result?.deletedCount?.toInt() ?: 0
    }

}
