package org.whiteprint.platform.adapter.security.verifier.reactive.configuration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.whiteprint.platform.core.security.model.AccessTokenClaims
import org.whiteprint.platform.core.security.model.AccessTokenVerificationKey
import org.whiteprint.platform.core.security.model.RefreshTokenClaims
import org.whiteprint.platform.core.security.verifier.AccessTokenVerificationKeyResolver
import org.whiteprint.platform.core.security.verifier.RevocationChecker
import org.whiteprint.platform.infra.serializer.jackson.JacksonSerializer

/**
 * `policy.expected-issuers` 를 설정하지 않으면 검증기 빈 생성에서 실패한다(= 기동 실패).
 * 예전 기본값(Whiteprint·Sample-Auth)처럼 조용히 다른 발급자를 받거나 검증을 건너뛰지 않는다.
 */
class SecurityVerifierConfigurationTest {

    private val resolver = object : AccessTokenVerificationKeyResolver {
        override fun resolve(keyAlias: String, keyVersion: String?): AccessTokenVerificationKey = error("unused")
    }
    private val revocationChecker = object : RevocationChecker {
        override fun assertNotRevoked(claims: AccessTokenClaims) = Unit
        override fun assertNotRevoked(claims: RefreshTokenClaims) = Unit
    }

    private fun configuration(properties: SecurityVerifierConfigurationProperties) =
        SecurityVerifierConfiguration(properties, SecurityCacheConfigurationProperties())

    @Test
    @DisplayName("expected-issuers 가 없으면 accessTokenVerifier 빈 생성이 실패한다")
    fun missingExpectedIssuersFailsStartup() {
        val exception = assertThrows<IllegalArgumentException> {
            configuration(SecurityVerifierConfigurationProperties())
                .accessTokenVerifier(JacksonSerializer(), resolver, revocationChecker)
        }
        assertEquals(true, exception.message?.contains("expectedIssuers"))
    }

    @Test
    @DisplayName("expected-issuers 를 설정하면 생성된다")
    fun configuredExpectedIssuersStarts() {
        val properties = SecurityVerifierConfigurationProperties().apply { policy.expectedIssuers = listOf("Episode") }
        assertDoesNotThrow { configuration(properties).accessTokenVerifier(JacksonSerializer(), resolver, revocationChecker) }
    }
}
