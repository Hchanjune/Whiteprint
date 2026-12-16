package org.whiteprint.platform.adapter.event.inbox.store.jpa

import org.mockito.Mockito
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.context.annotation.Bean
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.whiteprint.platform.adapter.event.inbox.configuration.jpa.entity.EventInboxEntity
import org.whiteprint.platform.adapter.event.inbox.configuration.jpa.repository.JpaEventInboxRepository
import org.whiteprint.platform.core.kernel.serializer.Serializer

/** 인박스 자동 구성(JPA)을 그대로 띄운다 — 스토어 빈은 운영과 같은 경로로 만들어진다. */
@SpringBootApplication
@EnableJpaRepositories(basePackageClasses = [JpaEventInboxRepository::class])
@EntityScan(basePackageClasses = [EventInboxEntity::class])
class JpaInboxStoreTestApplication {

    @Bean
    fun serializer(): Serializer = Mockito.mock(Serializer::class.java)

}
