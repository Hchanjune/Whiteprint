package org.whiteprint.platform.infra.persistence.mongo.reactive.repository

import org.springframework.dao.DuplicateKeyException
import org.springframework.data.mongodb.core.FindAndModifyOptions
import org.springframework.data.mongodb.core.FindAndReplaceOptions
import org.springframework.data.mongodb.core.ReactiveMongoOperations
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.data.mongodb.repository.support.MappingMongoEntityInformation
import org.springframework.data.mongodb.repository.support.SimpleReactiveMongoRepository
import org.whiteprint.platform.infra.persistence.mongo.reactive.document.ProjectionDocument
import reactor.core.publisher.Mono
import java.time.Instant

class ProjectionRepositorySupport<T : ProjectionDocument>(
    entityInformation: MappingMongoEntityInformation<T, String>,
    private val mongoOperations: ReactiveMongoOperations,
) : SimpleReactiveMongoRepository<T, String>(entityInformation, mongoOperations) {

    private val entityClass = entityInformation.javaType
    private val collectionName = entityInformation.collectionName

    /**
     * 프로젝션 문서를 반영한다. 저장된 `version` 보다 **큰** 문서만 반영하고(stale 가드),
     * 늦게 도착한 옛 이벤트는 조용히 무시한다. JPA 쪽 짝은 `OptimizedJpaRepository.upsertProjection()`.
     *
     * 순서:
     * 1. `_id` 일치 + `version lt` 조건으로 교체한다(upsert 옵션 없이). 바뀌면 true.
     * 2. 바뀐 게 없으면(문서가 없거나, 있는데 같거나 더 새 버전) insert 한다. 들어가면 true.
     * 3. insert 가 중복 키로 실패하면 **그 `_id` 문서가 있는지**(soft delete 된 것 포함)로 까닭을 가린다.
     *    - 있다 → `_id` 충돌이다. 1번 교체를 **한 번 더** 시도해 바뀌면 true, 아니면 false(진짜 옛 이벤트).
     *      한 번 더 하는 까닭: 1번과 2번 사이에 다른 처리자가 같은 `_id` 를 더 낮은 version 으로 먼저
     *      넣었을 수 있다 — 그때 false 를 돌려주면 더 새로운 이 문서가 버려진다.
     *    - 없다 → `_id` 가 아닌 **다른 unique 인덱스** 충돌이다. 예외를 **그대로 다시 던진다**.
     *
     * ⚠ 다른 unique 인덱스 충돌을 false 로 뭉개면 안 된다. false 는 "옛 이벤트라 무시해도 된다"는 뜻이라
     *   호출부(프로젝터·인박스)가 정상 처리로 끝내고, 문서는 **에러 없이 빠진다**. 던져야 인박스에
     *   FAILED/DEAD 로 남아 눈에 보인다.
     *
     * 까닭은 예외 메시지(인덱스 이름)가 아니라 존재 여부 조회로 가린다 — 메시지 형식은 서버 버전·배포 형태에
     * 따라 달라지고, 인덱스 이름은 서비스가 정한다. 존재 확인 뒤에 교체를 다시 하므로, 그 사이 문서가
     * 물리 삭제되는 드문 경우에도 조용히 빠지지 않고 예외(→ 재시도) 쪽으로 넘어진다.
     *
     * @return 반영했으면 true, stale 가드에 걸려 무시했으면 false.
     * @throws DuplicateKeyException `_id` 가 아닌 다른 unique 인덱스와 충돌했을 때.
     */
    fun upsert(document: T): Mono<Boolean> {
        return replaceIfNewer(document)
            .flatMap { replaced ->
                if (replaced) Mono.just(true)
                else mongoOperations.insert(document, collectionName)
                    .thenReturn(true)
                    .onErrorResume(DuplicateKeyException::class.java) { duplicate ->
                        resolveDuplicateKey(document, duplicate)
                    }
            }
    }

    /** `_id` 일치 + 저장된 version 이 더 낮을 때만 교체한다. 교체했으면 true. */
    private fun replaceIfNewer(document: T): Mono<Boolean> {
        val query = Query(
            Criteria.where("_id").`is`(document.id)
                .and("version").lt(document.version)
        )
        return mongoOperations.findAndReplace(
            query,
            document,
            FindAndReplaceOptions.options().returnNew(),
            entityClass,
            collectionName,
        ).hasElement()
    }

    /** insert 중복 키의 까닭을 가린다 — `_id` 충돌이면 교체 재시도, 다른 unique 인덱스 충돌이면 다시 던진다. */
    private fun resolveDuplicateKey(document: T, duplicate: DuplicateKeyException): Mono<Boolean> {
        val byId = Query(Criteria.where("_id").`is`(document.id))
        return mongoOperations.exists(byId, entityClass, collectionName)
            .flatMap { exists ->
                if (exists) replaceIfNewer(document)
                else Mono.error(duplicate)
            }
    }

    override fun delete(entity: T): Mono<Void> {
        if (entity.useSoftDelete) {
            val query = Query(Criteria.where("_id").`is`(entity.id))
            val update = Update()
                .set("is_deleted", true)
                .set("deleted_at", Instant.now())
            return mongoOperations.findAndModify(
                query,
                update,
                FindAndModifyOptions.options(),
                entityClass,
                collectionName,
            ).then()
        }
        return super.delete(entity)
    }

    override fun deleteById(id: String): Mono<Void> {
        return findById(id).flatMap { delete(it) }
    }

}
