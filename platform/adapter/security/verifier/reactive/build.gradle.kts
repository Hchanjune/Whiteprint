plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

group = "org.whiteprint.platform.adapter.security.verifier"

dependencies {
    api(project(":platform:core:kernel"))
    api(project(":platform:infra:serializer:jackson"))

    api(project(":platform:core:security"))
    api(project(":platform:infra:security:jwt"))

    // Vault 연결·KMS 빈은 security:kms 가 한 번만 등록한다
    api(project(":platform:adapter:security:kms"))

    api(project(":platform:infra:cache:redis:servlet"))

    implementation("org.apache.commons:commons-pool2")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-aspectj")

    api("org.springframework.boot:spring-boot-starter-webflux")
    api("org.springframework.boot:spring-boot-starter-security")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")

    // 필터·엔트리포인트 단위 테스트(스프링 컨텍스트 없이 Mock 요청으로 돌린다)
    testImplementation(kotlin("test"))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
