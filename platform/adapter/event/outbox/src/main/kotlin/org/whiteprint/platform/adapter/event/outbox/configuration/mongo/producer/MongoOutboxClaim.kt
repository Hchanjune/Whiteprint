package org.whiteprint.platform.adapter.event.outbox.configuration.mongo.producer

import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.aggregation.Aggregation
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStatus
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import java.time.Instant

/**
 * Mongo 아웃박스 claim 의 조회·갱신 정의 — 동기·리액티브 스토어가 같이 쓴다.
 *
 * 순서 규칙([EventOutboxStore.claimPending]): 키마다 "끝나지 않은"(PENDING·PROCESSING·FAILED) 문서 중 _id 가 가장 작은
 * 문서(선두)를 찾고, 그 선두가 PENDING 일 때만 후보다. 선두가 PROCESSING·FAILED 면 그 키는 통째로 기다린다.
 *
 * 후보 조회와 잡기 사이에 틈이 있어도 순서는 지켜진다 — 선두보다 앞선 문서는 이미 끝났고(PUBLISHED·DEAD) 되돌아오지 않는다.
 * 잡기는 문서 단위로 원자적이다: `status = PENDING` 조건의 갱신에 이번 호출의 토큰을 심고, 토큰이 심긴 문서만 돌려준다 —
 * 두 인스턴스가 같은 후보를 봐도 한쪽만 가져간다.
 */
internal object MongoOutboxClaim {

    const val CLAIM_TOKEN = "claim_token"

    private val unfinished = listOf(
        EventOutboxStatus.PENDING.name,
        EventOutboxStatus.PROCESSING.name,
        EventOutboxStatus.FAILED.name,
    )

    /** 키가 있는 이벤트 — 키별 선두가 PENDING 인 것만, 오래된 순. 결과 문서의 `head_id` 가 잡을 _id 다. */
    fun orderedHeads(limit: Int): Aggregation = Aggregation.newAggregation(
        Aggregation.match(
            Criteria.where("status").`in`(unfinished)
                .and("partition_key").ne(EventOutboxStore.UNORDERED_PARTITION_KEY)
        ),
        Aggregation.sort(Sort.Direction.ASC, "_id"),
        Aggregation.group("partition_key").first("_id").`as`("head_id").first("status").`as`("head_status"),
        Aggregation.match(Criteria.where("head_status").`is`(EventOutboxStatus.PENDING.name)),
        Aggregation.sort(Sort.Direction.ASC, "head_id"),
        Aggregation.limit(limit.toLong()),
    )

    /** 키가 없는 이벤트(partition_key = 0) — 순서를 따지지 않는다. */
    fun unorderedPending(limit: Int): Query =
        Query(
            Criteria.where("status").`is`(EventOutboxStatus.PENDING)
                .and("partition_key").`is`(EventOutboxStore.UNORDERED_PARTITION_KEY)
        ).with(Sort.by(Sort.Direction.ASC, "_id")).limit(limit)

    fun pick(headIds: List<Long>, unorderedIds: List<Long>, limit: Int): List<Long> =
        (headIds + unorderedIds).sorted().take(limit)

    /** 아직 PENDING 인 후보만 잡는다. */
    fun claimQuery(ids: List<Long>): Query =
        Query(Criteria.where("_id").`in`(ids).and("status").`is`(EventOutboxStatus.PENDING))

    fun claimUpdate(token: String, now: Instant): Update =
        Update().set("status", EventOutboxStatus.PROCESSING)
            .inc("attempt_count", 1)
            .set("last_attempted_at", now)
            .set(CLAIM_TOKEN, token)

    /** 이번 호출이 실제로 잡은 문서. */
    fun claimedQuery(ids: List<Long>, token: String): Query =
        Query(
            Criteria.where("_id").`in`(ids)
                .and(CLAIM_TOKEN).`is`(token)
                .and("status").`is`(EventOutboxStatus.PROCESSING)
        ).with(Sort.by(Sort.Direction.ASC, "_id"))

    fun exhaustedQuery(maxAttempts: Int): Query =
        Query(Criteria.where("status").`is`(EventOutboxStatus.FAILED).and("attempt_count").gte(maxAttempts))

}
