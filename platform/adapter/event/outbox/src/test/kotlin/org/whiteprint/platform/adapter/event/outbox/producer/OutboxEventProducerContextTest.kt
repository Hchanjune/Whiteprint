package org.whiteprint.platform.adapter.event.outbox.producer

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.hchanjune.omk.core.context.ManagedContext
import io.github.hchanjune.omk.core.provider.CausationIdProvider
import io.github.hchanjune.omk.core.provider.SpanIdProvider
import io.github.hchanjune.omk.core.provider.TraceIdProvider
import io.github.hchanjune.omk.reactive.async.ManagedContextElement
import io.github.hchanjune.omk.servlet.Operations
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.context.OutboxEventContextProvider
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.producer.OutboxEventProducer
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.context.ReactiveOutboxEventContextProvider
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.producer.ReactiveMongoOutboxEventProducer
import org.whiteprint.platform.core.messaging.model.EventContext
import org.whiteprint.platform.core.messaging.outbox.EventContextProvider
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventProducer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * producer 가 봉투에 싣는 추적 정보(traceId · causationId · issuer) 검증 — 스레드에 OMK 문맥이 있을 때 · 없을 때 · 호출자가 직접 넘길 때.
 * 스토어는 메모리([RecordingOutboxStore])라 DB 가 필요 없다. 프록시 없이 직접 부르므로 트랜잭션 규칙은 여기서 보지 않는다
 * ([OutboxEventProducerTransactionTest]).
 */
class OutboxEventProducerContextTest {

    private val store = RecordingOutboxStore()
    private val warnings = ListAppender<ILoggingEvent>()
    private val omkLogger = LoggerFactory.getLogger(Operations::class.java) as Logger

    @BeforeEach
    fun attach() {
        Operations.clear()
        warnings.start()
        omkLogger.addAppender(warnings)
    }

    @AfterEach
    fun detach() {
        Operations.clear()
        omkLogger.detachAppender(warnings)
    }

    private fun servletProducer(provider: EventContextProvider = OutboxEventContextProvider()): EventProducer =
        OutboxEventProducer("test-service", store, provider, StubOutboxEventSerializer)

    private fun reactiveProducer(): EventProducer =
        ReactiveMongoOutboxEventProducer("test-service", store, ReactiveOutboxEventContextProvider(), StubOutboxEventSerializer)

    private fun managedContext(traceId: String, causationId: String, issuer: String) =
        ManagedContext(spanIdProvider = SpanIdProvider { "test-span" }).apply {
            injectTraceId(traceId)
            injectCausationId(causationId)
            injectIssuer(issuer)
        }

    private fun warnCount() = warnings.list.count { it.level == Level.WARN }

    private fun EventOutbox.trace() = Triple(traceId, causationId, issuer)

    /** 문맥이 없는 새 가상 스레드에서 돌린다 — 작업 풀과 같은 조건. */
    private fun onBareThread(block: () -> Unit) {
        Executors.newVirtualThreadPerTaskExecutor().use { it.submit(block).get(10, TimeUnit.SECONDS) }
    }

    @Test
    fun `문맥 없는 스레드 - WARN 없이 빈 값`() {
        val producer = servletProducer()

        onBareThread { repeat(3) { producer.produce(SampleEvent()) } }

        assertEquals(3, store.saved.size)
        assertTrue(store.saved.all { it.trace() == Triple("", "", "") })
        assertEquals(0, warnCount())
    }

    @Test
    fun `대조 - OMK 문맥을 직접 읽으면 WARN`() {
        onBareThread { Operations.context.traceId }

        assertEquals(1, warnCount())
    }

    @Test
    fun `문맥 없는 스레드 - 한 건에 id 한 번씩`() {
        val traceIds = AtomicInteger()
        val causationIds = AtomicInteger()
        val producer = servletProducer(
            OutboxEventContextProvider(
                traceIdProvider = object : TraceIdProvider {
                    override fun provideTraceId() = "trace-${traceIds.incrementAndGet()}"
                },
                causationIdProvider = object : CausationIdProvider {
                    override fun provideCausationId() = "cause-${causationIds.incrementAndGet()}"
                },
            )
        )

        onBareThread { repeat(2) { producer.produce(SampleEvent()) } }

        assertEquals(listOf(Triple("trace-1", "cause-1", ""), Triple("trace-2", "cause-2", "")), store.saved.map { it.trace() })
        assertEquals(0, warnCount())
    }

    @Test
    fun `서블릿 문맥 값을 싣는다`() {
        Operations.applyContext(managedContext("trace-req", "cause-req", "user-1"))

        servletProducer().produce(SampleEvent())

        assertEquals(Triple("trace-req", "cause-req", "user-1"), store.saved.single().trace())
        assertEquals(0, warnCount())
    }

    @Test
    fun `문맥 없는 스레드 - 넘긴 값이 실린다`() {
        val producer = servletProducer()

        onBareThread { producer.produce(SampleEvent(), EventContext("trace-x", "cause-x", "user-x")) }

        assertEquals(Triple("trace-x", "cause-x", "user-x"), store.saved.single().trace())
        assertEquals(0, warnCount())
    }

    @Test
    fun `넘긴 값이 스레드 문맥보다 우선`() {
        Operations.applyContext(managedContext("trace-req", "cause-req", "user-1"))

        servletProducer().produce(SampleEvent(), EventContext("trace-x", "cause-x", "user-x", mapOf("k" to "v")))

        val saved = store.saved.single()
        assertEquals(Triple("trace-x", "cause-x", "user-x"), saved.trace())
        assertEquals(mapOf("k" to "v").toString(), saved.metadataJson)
    }

    @Test
    fun `produceAll - 같은 값으로 모두`() {
        servletProducer().produceAll(listOf(SampleEvent(1), SampleEvent(2)), EventContext("trace-x", "cause-x", "user-x"))

        assertEquals(2, store.saved.size)
        assertTrue(store.saved.all { it.trace() == Triple("trace-x", "cause-x", "user-x") })
    }

    @Test
    fun `리액티브 - 서블릿 문맥을 읽지 않는다`() {
        Operations.applyContext(managedContext("trace-servlet", "cause-servlet", "user-servlet"))

        reactiveProducer().produce(SampleEvent())

        assertEquals(Triple("", "", ""), store.saved.single().trace())
        assertEquals(0, warnCount())
    }

    @Test
    fun `리액티브 - 스레드에 묶인 문맥을 싣는다`() {
        val producer = reactiveProducer()

        runBlocking(ManagedContextElement(managedContext("trace-handler", "cause-handler", "user-2"))) {
            producer.produce(SampleEvent())
        }

        assertEquals(Triple("trace-handler", "cause-handler", "user-2"), store.saved.single().trace())
    }

    @Test
    fun `리액티브 - 넘긴 값이 실린다`() {
        val producer = reactiveProducer()

        onBareThread { producer.produce(SampleEvent(), EventContext("trace-x", "cause-x", "user-x")) }

        assertEquals(Triple("trace-x", "cause-x", "user-x"), store.saved.single().trace())
        assertEquals(0, warnCount())
    }

    @Test
    fun `옛 구현체 - 넘긴 값은 버리고 그대로 낸다`() {
        val produced = mutableListOf<Any>()
        val legacy = object : EventProducer {
            override fun produce(event: org.whiteprint.platform.core.messaging.model.Event) {
                produced += event
            }
        }

        legacy.produce(SampleEvent(7), EventContext("trace-x", "cause-x", "user-x"))

        assertEquals(listOf<Any>(SampleEvent(7)), produced)
    }
}
