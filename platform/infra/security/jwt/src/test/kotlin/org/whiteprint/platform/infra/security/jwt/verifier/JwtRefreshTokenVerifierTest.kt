package org.whiteprint.platform.infra.security.jwt.verifier

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.whiteprint.platform.core.security.model.AccessTokenClaims
import org.whiteprint.platform.core.security.model.RefreshToken
import org.whiteprint.platform.core.security.model.RefreshTokenClaims
import org.whiteprint.platform.core.security.model.RefreshTokenVerificationKey
import org.whiteprint.platform.core.security.policy.SecurityException
import org.whiteprint.platform.core.security.policy.SecurityPolicy
import org.whiteprint.platform.core.security.verifier.RefreshTokenVerificationKeyResolver
import org.whiteprint.platform.core.security.verifier.RevocationChecker
import org.whiteprint.platform.infra.serializer.jackson.JacksonSerializer
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.util.Base64

/**
 * refresh 검증기는 refresh 키 별칭으로 서명된 토큰만 받는다 — access 토큰을 refresh 로 내밀면 401.
 */
class JwtRefreshTokenVerifierTest {

    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val resolvedAliases = mutableListOf<String>()

    private val verifier = JwtRefreshTokenVerifier(
        keyAlias = "refresh-token-sig",
        expectedIssuers = listOf("Episode"),
        serializer = JacksonSerializer(),
        keyResolver = object : RefreshTokenVerificationKeyResolver {
            override fun resolve(keyAlias: String, keyVersion: String?): RefreshTokenVerificationKey {
                resolvedAliases += keyAlias
                return RefreshTokenVerificationKey(keyAlias, keyVersion, keyPair.public)
            }
        },
        revocationChecker = object : RevocationChecker {
            override fun assertNotRevoked(claims: AccessTokenClaims) = Unit
            override fun assertNotRevoked(claims: RefreshTokenClaims) = Unit
        },
    )

    private fun signedToken(kid: String, iss: String = "Episode", forge: Boolean = false): String {
        val now = Instant.now().epochSecond
        val header = encoder.encodeToString("""{"typ":"JWT","kid":"$kid","ver":"1","alg":"RS256"}""".toByteArray())
        val payload = encoder.encodeToString(
            """{"jti":"j1","sub":"u1","iss":"$iss","aud":["web"],"iat":${now - 10},"exp":${now + 600},"prm":[]}""".toByteArray()
        )
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(if (forge) KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair().private else keyPair.private)
            update("$header.$payload".toByteArray())
        }.sign()
        return "$header.$payload.${encoder.encodeToString(signature)}"
    }

    @Test
    @DisplayName("refresh 키 별칭으로 서명된 토큰은 통과한다")
    fun refreshTokenPasses() {
        assertEquals("u1", verifier.verifyOrThrow(RefreshToken(signedToken("refresh-token-sig"))).subject)
    }

    @Test
    @DisplayName("access 키 별칭(kid=access-token-sig) 토큰은 서명이 맞아도 키 조회 없이 TOKEN_INVALID")
    fun accessTokenIsRejected() {
        val exception = assertThrows<SecurityException> {
            verifier.verifyOrThrow(RefreshToken(signedToken("access-token-sig")))
        }
        assertEquals(SecurityPolicy.TOKEN_INVALID.code, exception.code)
        assertTrue(resolvedAliases.isEmpty())
    }

    @Test
    @DisplayName("iss 가 다르면·서명이 틀리면 TOKEN_INVALID")
    fun wrongIssuerOrForgedSignatureIsRejected() {
        listOf(signedToken("refresh-token-sig", iss = "Sample"), signedToken("refresh-token-sig", forge = true)).forEach { token ->
            val exception = assertThrows<SecurityException> { verifier.verifyOrThrow(RefreshToken(token)) }
            assertEquals(SecurityPolicy.TOKEN_INVALID.code, exception.code)
        }
    }
}
