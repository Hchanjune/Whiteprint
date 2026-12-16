plugins {
    kotlin("jvm")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
    kotlin("plugin.spring")
}

group = "org.whiteprint.platform.infra.messaging.kafka"

repositories {
    mavenCentral()
}

dependencies {
    api(project(":platform:core:kernel"))
    api(project(":platform:core:messaging"))

    api(project(":platform:infra:serializer:jackson"))

    api("org.springframework.kafka:spring-kafka")

    implementation("org.slf4j:slf4j-api")

    // 전달 결과 전파 단위 검증(KafkaTemplate 목 — 브로커 불필요)
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}