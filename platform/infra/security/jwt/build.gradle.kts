plugins {
    kotlin("jvm")
}

group = "org.whiteprint.platform.infra.security"

dependencies {
    api(project(":platform:core:security"))

    api("io.jsonwebtoken:jjwt-api:0.13.0")
    api("io.jsonwebtoken:jjwt-impl:0.13.0")
    api("io.jsonwebtoken:jjwt-jackson:0.13.0")

    // 검증기 단위 테스트 — 실제 직렬화기로 토큰 헤더·페이로드를 해석한다(스프링 컨텍스트는 쓰지 않는다)
    testImplementation(project(":platform:infra:serializer:jackson"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
