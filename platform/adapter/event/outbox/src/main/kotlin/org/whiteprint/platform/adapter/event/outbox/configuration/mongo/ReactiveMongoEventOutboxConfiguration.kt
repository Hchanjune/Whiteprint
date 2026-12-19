package org.whiteprint.platform.adapter.event.outbox.configuration.mongo

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.mongodb.core.ReactiveMongoTemplate
import org.springframework.util.ClassUtils
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.producer.OutboxEventEnveloper
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.serializer.OutboxEventSerializerImpl
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.context.EmptyOutboxEventContextProvider
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.context.ReactiveOutboxEventContextProvider
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.producer.ReactiveMongoEventOutboxStore
import org.whiteprint.platform.adapter.event.outbox.configuration.mongo.producer.ReactiveMongoOutboxEventProducer
import org.whiteprint.platform.core.kernel.serializer.Serializer
import org.whiteprint.platform.core.messaging.contract.EventEnveloper
import org.whiteprint.platform.core.messaging.outbox.EventContextProvider
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import org.whiteprint.platform.core.messaging.outbox.EventProducer
import org.whiteprint.platform.core.messaging.outbox.OutboxEventSerializer

@Configuration
@ConditionalOnProperty(
    prefix = "adapter.event.outbox",
    name = ["infrastructure-implementation"],
    havingValue = "mongo",
)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
class ReactiveMongoEventOutboxConfiguration {

    @Bean
    fun eventEnveloper(): EventEnveloper = OutboxEventEnveloper()

    @Bean
    fun eventOutboxStore(reactiveMongoTemplate: ReactiveMongoTemplate): EventOutboxStore =
        ReactiveMongoEventOutboxStore(reactiveMongoTemplate)

    @Bean
    fun eventContextProvider(): EventContextProvider =
        // 서블릿 쪽 스레드 문맥은 읽지 않는다 — 리액티브 OMK 의 스레드에 묶인 문맥만 읽고, 그것도 없으면 빈 값
        if (ClassUtils.isPresent(REACTIVE_OPERATIONS, javaClass.classLoader)) ReactiveOutboxEventContextProvider()
        else EmptyOutboxEventContextProvider()

    @Bean
    fun outBoxEventSerializer(serializer: Serializer): OutboxEventSerializer =
        OutboxEventSerializerImpl(serializer)

    @Bean
    fun eventProducer(
        outboxStore: EventOutboxStore,
        eventContextProvider: EventContextProvider,
        eventSerializer: OutboxEventSerializer,
        @Value("\${spring.application.name}") applicationName: String,
    ): EventProducer = ReactiveMongoOutboxEventProducer(
        producer = applicationName,
        outboxStore = outboxStore,
        eventContextProvider = eventContextProvider,
        eventSerializer = eventSerializer,
    )

    private companion object {
        const val REACTIVE_OPERATIONS = "io.github.hchanjune.omk.reactive.ReactiveOperations"
    }
}
