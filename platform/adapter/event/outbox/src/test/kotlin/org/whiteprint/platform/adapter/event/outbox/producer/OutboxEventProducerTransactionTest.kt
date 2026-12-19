package org.whiteprint.platform.adapter.event.outbox.producer

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.context.OutboxEventContextProvider
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.producer.OutboxEventProducer
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.ReactiveMongoEventOutboxConfiguration
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.context.ReactiveOutboxEventContextProvider
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.producer.ReactiveMongoOutboxEventProducer
import org.whiteprint.platform.core.messaging.model.EventContext
import org.whiteprint.platform.core.messaging.outbox.EventProducer

/**
 * producer 의 트랜잭션 규칙 — TransactionManager 빈이 **있는** 컨텍스트에서 본다(없으면 프록시가 걸리지 않아 차이가 드러나지 않는다).
 * - JPA 구성의 [OutboxEventProducer] 는 트랜잭션 밖 호출을 거부한다(`MANDATORY`) — 추적 정보를 직접 넘겨도 같다
 * - 리액티브 Mongo 구성의 [ReactiveMongoOutboxEventProducer] 는 TransactionManager 가 있어도 트랜잭션 없이 적는다
 */
class OutboxEventProducerTransactionTest {

    /** 시작 · 끝만 기억하는 TransactionManager — DB 없이 "트랜잭션 안인가"만 가른다. */
    class FlagTransactionManager : AbstractPlatformTransactionManager() {
        private val active = ThreadLocal.withInitial { false }

        override fun doGetTransaction(): Any = Any()

        override fun isExistingTransaction(transaction: Any): Boolean = active.get()

        override fun doBegin(transaction: Any, definition: TransactionDefinition) = active.set(true)

        override fun doCommit(status: DefaultTransactionStatus) = Unit

        override fun doRollback(status: DefaultTransactionStatus) = Unit

        override fun doCleanupAfterCompletion(transaction: Any) = active.set(false)
    }

    @Configuration
    @EnableTransactionManagement
    class WithTransactionManager {

        @Bean
        fun transactionManager(): PlatformTransactionManager = FlagTransactionManager()

        @Bean
        fun store() = RecordingOutboxStore()

        @Bean
        fun jpaProducer(store: RecordingOutboxStore): EventProducer =
            OutboxEventProducer("test-service", store, OutboxEventContextProvider(), StubOutboxEventSerializer)

        @Bean
        fun reactiveProducer(store: RecordingOutboxStore): EventProducer =
            ReactiveMongoOutboxEventProducer("test-service", store, ReactiveOutboxEventContextProvider(), StubOutboxEventSerializer)
    }

    private val context = AnnotationConfigApplicationContext(WithTransactionManager::class.java)
    private val store = context.getBean(RecordingOutboxStore::class.java)
    private val jpaProducer = context.getBean("jpaProducer", EventProducer::class.java)
    private val reactiveProducer = context.getBean("reactiveProducer", EventProducer::class.java)
    private val transaction = TransactionTemplate(context.getBean(PlatformTransactionManager::class.java))
    private val explicit = EventContext("trace-x", "cause-x", "user-x")

    @AfterEach
    fun close() = context.close()

    @Test
    fun `JPA - 트랜잭션 밖이면 거부`() {
        assertTrue(AopUtils.isAopProxy(jpaProducer))

        assertThrows(IllegalTransactionStateException::class.java) { jpaProducer.produce(SampleEvent()) }
        assertThrows(IllegalTransactionStateException::class.java) { jpaProducer.produce(SampleEvent(), explicit) }
        assertEquals(0, store.saved.size)
    }

    @Test
    fun `JPA - 트랜잭션 안이면 적힌다`() {
        transaction.executeWithoutResult {
            jpaProducer.produce(SampleEvent())
            jpaProducer.produce(SampleEvent(), explicit)
        }

        assertEquals(2, store.saved.size)
        assertEquals("trace-x", store.saved.last().traceId)
    }

    @Test
    fun `리액티브 - TM 이 있어도 트랜잭션 없이 적힌다`() {
        reactiveProducer.produce(SampleEvent())
        reactiveProducer.produce(SampleEvent(), explicit)

        assertEquals(2, store.saved.size)
        assertEquals("trace-x", store.saved.last().traceId)
    }

    @Test
    fun `리액티브 - 트랜잭션 안에서도 적힌다`() {
        transaction.executeWithoutResult { reactiveProducer.produce(SampleEvent(), explicit) }

        assertEquals("trace-x", store.saved.single().traceId)
    }

    @Test
    fun `리액티브 구성 - 전용 producer 와 provider`() {
        val configuration = ReactiveMongoEventOutboxConfiguration()

        val provider = configuration.eventContextProvider()
        val producer = configuration.eventProducer(store, provider, StubOutboxEventSerializer, "test-service")

        assertTrue(provider is ReactiveOutboxEventContextProvider)
        assertTrue(producer is ReactiveMongoOutboxEventProducer)
    }
}
