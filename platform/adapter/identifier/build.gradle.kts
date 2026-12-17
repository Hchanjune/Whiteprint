plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

group = "org.whiteprint.platform.adapter.identifier"

dependencies {
    api(project(":platform:core:kernel"))

    compileOnly("org.springframework.boot:spring-boot")

    // 인스턴스 번호 임차 저장소. 전부 선택이다 — 소비 서비스가 이미 갖고 있는 것만 쓰인다
    // (PostgreSQL 은 JDK 의 javax.sql 만 쓰므로 의존이 없다).
    compileOnly("org.springframework.data:spring-data-mongodb")
    compileOnly("org.mongodb:mongodb-driver-sync")
    compileOnly("org.mongodb:mongodb-driver-reactivestreams")
    compileOnly("io.projectreactor:reactor-core")
    compileOnly("org.springframework.data:spring-data-redis")

    // spring.factories 등록이 실제로 먹는지까지 부팅으로 확인한다
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // 스프링이 Kotlin 클래스를 인스턴스화할 때 필요하다. 실제 서비스는 Kotlin+Spring 이라 항상 갖고 있고,
    // 이 모듈은 테스트에서만 직접 필요하다.
    testImplementation(kotlin("reflect"))

    // 임차 저장소 실측 검증(로컬 Postgres/Mongo/Redis 필요 — 접속 불가 시 자동 skip)
    testImplementation("org.postgresql:postgresql")
    testImplementation("com.zaxxer:HikariCP")
    testImplementation("org.springframework.data:spring-data-mongodb")
    testImplementation("org.mongodb:mongodb-driver-sync")
    testImplementation("org.mongodb:mongodb-driver-reactivestreams")
    testImplementation("io.projectreactor:reactor-core")
    testImplementation("org.springframework.data:spring-data-redis")
    testImplementation("io.lettuce:lettuce-core")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
