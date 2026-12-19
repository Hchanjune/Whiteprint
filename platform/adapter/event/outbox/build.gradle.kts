plugins {
    kotlin("jvm")
    kotlin("plugin.jpa")
    kotlin("plugin.spring")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

group = "org.whiteprint.platform.adapter.messaging"

repositories {
    mavenCentral()
}

dependencies {
    api(project(":platform:core:messaging"))
    api(project(":platform:infra:persistence:jpa"))
    api(project(":platform:infra:persistence:mongo:servlet"))

    api(project(":platform:infra:observability:servlet"))
    // 리액티브 구성의 EventContextProvider 가 리액티브 OMK 의 스레드에 묶인 문맥을 읽는다 — 리액티브 서비스가 직접 물고 온다
    compileOnly(project(":platform:infra:observability:reactive"))
    compileOnly("io.projectreactor:reactor-core")
    compileOnly("org.springframework.data:spring-data-mongodb")

    implementation("org.springframework.boot:spring-boot-autoconfigure")

    // 재시도 복귀·claim 실측 검증(로컬 Postgres/Mongo 필요 — 접속 불가 시 자동 skip)
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // 폴러 여러 대 + 실제 스토어로 파티션 키별 발행 순서를 검증한다
    testImplementation(project(":platform:adapter:event:publisher"))
    testImplementation("org.postgresql:postgresql")
    testImplementation("org.springframework.data:spring-data-mongodb")
    testImplementation("org.mongodb:mongodb-driver-sync")
    testImplementation("org.mongodb:mongodb-driver-reactivestreams")
    testImplementation("io.projectreactor:reactor-core")
    // producer·EventContextProvider 검증 — 리액티브 OMK 의 스레드에 묶인 문맥을 코루틴으로 심는다
    testImplementation(project(":platform:infra:observability:reactive"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}