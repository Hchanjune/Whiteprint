package org.whiteprint.platform.infra.persistence.mongo.servlet.repository

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.mongodb.core.FindAndReplaceOptions
import org.springframework.data.mongodb.core.MongoOperations
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.repository.support.MappingMongoEntityInformation
import org.whiteprint.platform.infra.persistence.mongo.servlet.document.ProjectionDocument
import java.time.Instant

/**
 * [OptimizedMongoRepository.upsert] 규칙 — stale 은 false, `_id` 가 아닌 unique 인덱스 충돌은 던진다.
 * MongoOperations 를 목으로 세워 호출 순서와 결과만 본다(인프라 불필요).
 */
class OptimizedMongoRepositoryUpsertTest {

    class OwnedDocument(
        override val id: String,
        override val version: Long,
        val ownerAccountId: String = "owner-1",
        override val insertedAt: Instant = Instant.EPOCH,
        override val updatedAt: Instant = Instant.EPOCH,
        override val isDeleted: Boolean = false,
        override val deletedAt: Instant? = null,
    ) : ProjectionDocument()

    private val operations: MongoOperations = mock(MongoOperations::class.java)

    @Suppress("UNCHECKED_CAST")
    private val entityInformation = (mock(MappingMongoEntityInformation::class.java)
        as MappingMongoEntityInformation<OwnedDocument, String>).also {
        `when`(it.javaType).thenReturn(OwnedDocument::class.java)
        `when`(it.collectionName).thenReturn(COLLECTION)
    }

    private val repository = OptimizedMongoRepository(entityInformation, operations)

    private val document = OwnedDocument(id = "doc-1", version = 5)

    private fun stubReplace(first: OwnedDocument?, vararg next: OwnedDocument?) {
        `when`(
            operations.findAndReplace(
                any(Query::class.java), eq(document), any(FindAndReplaceOptions::class.java),
                eq(OwnedDocument::class.java), eq(COLLECTION),
            )
        ).thenReturn(first, *next)
    }

    private fun stubInsertSucceeds() {
        `when`(operations.insert(document, COLLECTION)).thenReturn(document)
    }

    private fun stubInsertFails(duplicate: DuplicateKeyException) {
        `when`(operations.insert(document, COLLECTION)).thenThrow(duplicate)
    }

    private fun stubExists(exists: Boolean) {
        `when`(operations.exists(any(Query::class.java), eq(OwnedDocument::class.java), eq(COLLECTION)))
            .thenReturn(exists)
    }

    private fun verifyReplaceCalls(count: Int): List<Query> {
        val queries = ArgumentCaptor.forClass(Query::class.java)
        val options = ArgumentCaptor.forClass(FindAndReplaceOptions::class.java)
        verify(operations, times(count)).findAndReplace(
            queries.capture(), eq(document), options.capture(), eq(OwnedDocument::class.java), eq(COLLECTION),
        )
        // upsert 옵션을 쓰면 옛 이벤트가 같은 _id 로 insert 를 시도해 중복 키 예외가 된다.
        options.allValues.forEach { assertFalse(it.isUpsert, "findAndReplace 는 upsert 옵션 없이 불러야 한다") }
        return queries.allValues
    }

    private fun verifyInsertCalls(count: Int) {
        verify(operations, times(count)).insert(document, COLLECTION)
    }

    private fun verifyExistsCalls(count: Int) {
        verify(operations, times(count)).exists(any(Query::class.java), eq(OwnedDocument::class.java), eq(COLLECTION))
    }

    @Test
    @DisplayName("새 문서 — 교체할 게 없으면 insert 하고 true")
    fun insertsNewDocument() {
        stubReplace(null)
        stubInsertSucceeds()

        assertTrue(repository.upsert(document))

        verifyReplaceCalls(1)
        verifyInsertCalls(1)
        verifyExistsCalls(0)
    }

    @Test
    @DisplayName("더 낮은 version 이 있으면 교체하고 true — insert 는 하지 않는다")
    fun replacesOlderVersion() {
        stubReplace(document)

        assertTrue(repository.upsert(document))

        val query = verifyReplaceCalls(1).single().queryObject
        assertEquals("doc-1", query["_id"])
        assertEquals(org.bson.Document("\$lt", 5L), query["version"])
        verify(operations, never()).insert(any(OwnedDocument::class.java), any(String::class.java))
    }

    @Test
    @DisplayName("같거나 더 높은 version 이 있으면(옛 이벤트) false")
    fun ignoresStaleEvent() {
        stubReplace(null, null)
        stubInsertFails(DuplicateKeyException("E11000 _id_ dup key"))
        stubExists(true)

        assertFalse(repository.upsert(document))

        verifyReplaceCalls(2)
        verifyInsertCalls(1)
        verifyExistsCalls(1)
    }

    @Test
    @DisplayName("경쟁 — 그 사이 더 낮은 version 이 먼저 들어갔으면 다시 교체해 true")
    fun retriesReplaceWhenLowerVersionInsertedConcurrently() {
        stubReplace(null, document)
        stubInsertFails(DuplicateKeyException("E11000 _id_ dup key"))
        stubExists(true)

        assertTrue(repository.upsert(document))

        verifyReplaceCalls(2)
        verifyInsertCalls(1)
        val exists = ArgumentCaptor.forClass(Query::class.java)
        verify(operations).exists(exists.capture(), eq(OwnedDocument::class.java), eq(COLLECTION))
        // 존재 확인은 _id 만 본다 — soft delete 된 문서도 "있다"로 친다.
        assertEquals(org.bson.Document("_id", "doc-1"), exists.value.queryObject)
    }

    @Test
    @DisplayName("_id 문서가 없는데 중복 키면 다른 unique 인덱스 충돌 — 삼키지 않고 그대로 던진다")
    fun rethrowsWhenAnotherUniqueIndexConflicts() {
        val duplicate = DuplicateKeyException("E11000 uk_owner_account_id_visual_novel_id dup key")
        stubReplace(null)
        stubInsertFails(duplicate)
        stubExists(false)

        val thrown = assertThrows<DuplicateKeyException> { repository.upsert(document) }

        assertSame(duplicate, thrown)
        verifyReplaceCalls(1)
        verifyExistsCalls(1)
    }

    @Test
    @DisplayName("교체 자체가 다른 unique 인덱스와 부딪히면 그 예외도 그대로 올라온다")
    fun propagatesDuplicateKeyFromReplace() {
        val duplicate = DuplicateKeyException("E11000 uk_owner_account_id_visual_novel_id dup key")
        `when`(
            operations.findAndReplace(
                any(Query::class.java), eq(document), any(FindAndReplaceOptions::class.java),
                eq(OwnedDocument::class.java), eq(COLLECTION),
            )
        ).thenThrow(duplicate)

        val thrown = assertThrows<DuplicateKeyException> { repository.upsert(document) }

        assertSame(duplicate, thrown)
        verify(operations, never()).insert(any(OwnedDocument::class.java), any(String::class.java))
    }

    private companion object {
        const val COLLECTION = "owned_documents"
    }

}
