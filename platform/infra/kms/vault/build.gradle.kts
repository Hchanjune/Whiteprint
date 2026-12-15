plugins {
    kotlin("jvm")
}

group = "org.whiteprint.platform.infra.kms"

dependencies {
    api(project(":platform:core:kms"))
    implementation("com.github.ben-manes.caffeine:caffeine:3.1.8")
    api("org.springframework.vault:spring-vault-core:4.0.1")

    // Vault 응답 해석 단위 테스트 — Vault 없이 VaultOperations 를 대역으로 세운다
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
