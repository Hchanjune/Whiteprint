package org.whiteprint.platform.adapter.security.verifier.reactive.filter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.authentication.InsufficientAuthenticationException
import org.springframework.vault.VaultException
import org.springframework.web.server.WebFilterChain
import org.whiteprint.platform.adapter.security.verifier.reactive.configuration.SecurityVerifierConfigurationProperties
import org.whiteprint.platform.adapter.security.verifier.reactive.security.AccessTokenVerificationKeyResolverImpl
import org.whiteprint.platform.adapter.security.verifier.reactive.security.PermittedPathProvider
import org.whiteprint.platform.core.kms.model.KeyBundle
import org.whiteprint.platform.core.kms.model.KeyId
import org.whiteprint.platform.core.kms.model.KeySide
import org.whiteprint.platform.core.kms.policy.KmsException
import org.whiteprint.platform.core.kms.policy.KmsPolicy
import org.whiteprint.platform.core.kms.service.KeyMaterialProvider
import org.whiteprint.platform.core.security.model.AccessTokenClaims
import org.whiteprint.platform.core.security.model.RefreshTokenClaims
import org.whiteprint.platform.core.security.verifier.RevocationChecker
import org.whiteprint.platform.infra.security.jwt.verifier.JwtAccessTokenVerifier
import org.whiteprint.platform.infra.serializer.jackson.JacksonSerializer
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.Base64

/**
 * 실제 검증기·키 리졸버로 웹필터 → 엔트리포인트까지 돌려 클라이언트가 받는 상태·코드를 본다(서블릿 쪽과 같은 기대값).
 * 잘못된 토큰·없는 kid 는 401 TOKEN_INVALID, 키 저장소 장애는 500 TOKEN_VERIFICATION_INTERNAL_ERROR.
 */
class StatelessWebSecurityFilterTest {

    private val serializer = JacksonSerializer()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    // 기본: Vault 에 없는 키(VaultKeyMaterialProvider 가 던지는 것과 같은 예외)
    private var keyLookup: (KeyId) -> KeyBundle = { keyId ->
        throw KmsException(KmsPolicy.KEY_NOT_FOUND, mapOf("keyId" to keyId.alias, "version" to keyId.version.toString()))
    }

    private val keyMaterialProvider = object : KeyMaterialProvider {
        override fun getKeyBundle(keyId: KeyId, side: KeySide): KeyBundle = keyLookup(keyId)
    }

    private val filter = StatelessWebSecurityFilter(
        permittedPathProvider = PermittedPathProvider(
            SecurityVerifierConfigurationProperties(
                permittedEntryPoints = mutableListOf(SecurityVerifierConfigurationProperties.Rule("/public/**", "GET"))
            )
        ),
        accessTokenVerifier = JwtAccessTokenVerifier(
            headerName = "Authorization",
            scheme = "Bearer",
            keyAlias = "access-token-sig",
            expectedIssuers = listOf("Episode"),
            serializer = serializer,
            keyResolver = AccessTokenVerificationKeyResolverImpl(keyMaterialProvider),
            revocationChecker = object : RevocationChecker {
                override fun assertNotRevoked(claims: AccessTokenClaims) = Unit
                override fun assertNotRevoked(claims: RefreshTokenClaims) = Unit
            },
        ),
    )

    private val entryPoint = SecurityServerAuthenticationEntryPoint(serializer)

    private fun segment(json: String) = encoder.encodeToString(json.toByteArray())

    // 서명은 보지 않는 경로(키 조회 전후)만 다루므로 서명 자리는 아무 base64url 이면 된다
    private fun tokenWithKid(kid: String, ver: String = "1"): String {
        val now = Instant.now().epochSecond
        val header = segment("""{"typ":"JWT","kid":"$kid","ver":"$ver","alg":"RS256"}""")
        val payload = segment(
            """{"jti":"j1","sub":"u1","iss":"Episode","aud":["web"],"iat":${now - 10},"exp":${now + 600},"prm":[]}"""
        )
        return "$header.$payload.${segment("sig")}"
    }

    private fun filter(token: String, path: String = "/api/me"): Pair<MockServerWebExchange, Boolean> {
        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.get(path).header("Authorization", "Bearer $token")
        )
        var chained = false
        filter.filter(exchange, WebFilterChain { chained = true; Mono.empty() }).block()
        return exchange to chained
    }

    /** 인증이 필요한 경로에서 Spring Security 가 엔트리포인트를 부른 뒤 클라이언트가 받는 응답 */
    private fun clientResponse(token: String): Pair<Int, Map<*, *>> {
        val (exchange, _) = filter(token)
        entryPoint.commence(exchange, InsufficientAuthenticationException("unauthenticated")).block()
        val body = exchange.response.bodyAsString.block()!!
        return exchange.response.statusCode!!.value() to serializer.deserializeFromJson(body, Map::class.java)
    }

    @Test
    @DisplayName("base64url 이 아닌 토큰 → 401 TOKEN_INVALID (이전: 500 TOKEN_VERIFICATION_INTERNAL_ERROR)")
    fun malformedTokenIs401() {
        val (status, body) = clientResponse("!!!.@@@.###")
        assertEquals(401, status)
        assertEquals("TOKEN_INVALID", body["data"])
    }

    @Test
    @DisplayName("설정 별칭이 아닌 kid(refresh-token-sig·없는 키) → 키 조회 없이 401 TOKEN_INVALID")
    fun otherKidIs401() {
        var lookups = 0
        keyLookup = { lookups++; throw IllegalStateException("조회되면 안 된다") }
        listOf("refresh-token-sig", "unknown-key").forEach { kid ->
            val (status, body) = clientResponse(tokenWithKid(kid))
            assertEquals(401, status)
            assertEquals("TOKEN_INVALID", body["data"])
        }
        assertEquals(0, lookups)
    }

    @Test
    @DisplayName("설정 별칭이지만 KMS 에 없는 버전 → 401 TOKEN_INVALID (이전: 500 TOKEN_VERIFICATION_INTERNAL_ERROR)")
    fun unknownKeyVersionIs401() {
        val (status, body) = clientResponse(tokenWithKid("access-token-sig", ver = "999"))
        assertEquals(401, status)
        assertEquals("TOKEN_INVALID", body["data"])
    }

    @Test
    @DisplayName("키 저장소(Vault) 장애 → 그대로 500 TOKEN_VERIFICATION_INTERNAL_ERROR, 원인 문구는 응답에 없다")
    fun keyStoreFailureStays500() {
        keyLookup = { throw VaultException("I/O error on GET request: Connection refused") }
        val (status, body) = clientResponse(tokenWithKid("access-token-sig"))
        assertEquals(500, status)
        assertEquals("TOKEN_VERIFICATION_INTERNAL_ERROR", body["data"])
        assertFalse((body["message"] as String).contains("Connection refused"))
    }

    @Test
    @DisplayName("permitted 경로: 잘못된 토큰·없는 kid·키 저장소 장애 모두 예전처럼 막지 않고 익명으로 통과")
    fun permittedPathStillPassesThrough() {
        listOf("!!!.@@@.###", tokenWithKid("unknown-key"), tokenWithKid("access-token-sig", ver = "999")).forEach { token ->
            val (exchange, chained) = filter(token, path = "/public/feed")
            assertNull(exchange.attributes[StatelessWebSecurityFilter.SECURITY_EXCEPTION_KEY])
            assertTrue(chained, "체인이 이어져야 한다")
        }
        keyLookup = { throw VaultException("Connection refused") }
        val (exchange, chained) = filter(tokenWithKid("access-token-sig"), path = "/public/feed")
        assertNull(exchange.attributes[StatelessWebSecurityFilter.SECURITY_EXCEPTION_KEY])
        assertTrue(chained)
    }
}
