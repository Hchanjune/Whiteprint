package org.whiteprint.platform.infra.security.jwt.verifier

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.whiteprint.platform.core.security.model.AccessToken
import org.whiteprint.platform.core.security.model.AccessTokenClaims
import org.whiteprint.platform.core.security.model.AccessTokenVerificationKey
import org.whiteprint.platform.core.security.model.RefreshTokenClaims
import org.whiteprint.platform.core.security.policy.SecurityException
import org.whiteprint.platform.core.security.policy.SecurityPolicy
import org.whiteprint.platform.core.security.verifier.AccessTokenVerificationKeyResolver
import org.whiteprint.platform.core.security.verifier.RevocationChecker
import org.whiteprint.platform.infra.serializer.jackson.JacksonSerializer
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.util.Base64

/**
 * 클라이언트가 보낸 잘못된 토큰(base64url 아님·JSON 아님·kid 모양 이상)은 전부 `TOKEN_INVALID` 로 끝나고,
 * 키 저장소 장애는 SecurityException 으로 바꾸지 않고 그대로 올라가는지(→ 필터에서 500) 확인한다.
 */
class JwtAccessTokenVerifierTest {

    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    private val noRevocation = object : RevocationChecker {
        override fun assertNotRevoked(claims: AccessTokenClaims) = Unit
        override fun assertNotRevoked(claims: RefreshTokenClaims) = Unit
    }

    private val resolvedAliases = mutableListOf<String>()

    private fun verifier(
        resolve: (String, String?) -> AccessTokenVerificationKey = { alias, version ->
            AccessTokenVerificationKey(alias, version, keyPair.public)
        },
    ) = JwtAccessTokenVerifier(
        headerName = "Authorization",
        scheme = "Bearer",
        keyAlias = "access-token-sig",
        expectedIssuers = listOf("Episode"),
        serializer = JacksonSerializer(),
        keyResolver = object : AccessTokenVerificationKeyResolver {
            override fun resolve(keyAlias: String, keyVersion: String?): AccessTokenVerificationKey {
                resolvedAliases += keyAlias
                return resolve(keyAlias, keyVersion)
            }
        },
        revocationChecker = noRevocation,
    )

    private fun segment(json: String) = encoder.encodeToString(json.toByteArray())

    private fun header(kid: String = "access-token-sig", ver: String = "1", typ: String = "JWT", alg: String = "RS256") =
        segment("""{"typ":"$typ","kid":"$kid","ver":"$ver","alg":"$alg"}""")

    // iss 를 null 로 주면 iss 필드 자체를 뺀다
    private fun payload(iss: String? = "Episode"): String {
        val now = Instant.now().epochSecond
        val issField = iss?.let { "\"iss\":\"$it\"," } ?: ""
        return segment(
            """{"jti":"j1","sub":"u1",$issField"aud":["web"],"iat":${now - 10},"exp":${now + 600},"prm":["USER"]}"""
        )
    }

    private fun signed(header: String, payload: String, signingKey: java.security.PrivateKey = keyPair.private): String {
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(signingKey)
            update("$header.$payload".toByteArray())
        }.sign()
        return "$header.$payload.${encoder.encodeToString(signature)}"
    }

    private fun assertInvalid(token: String, verifier: JwtAccessTokenVerifier = verifier()) {
        val exception = assertThrows<SecurityException> { verifier.verifyOrThrow(AccessToken(token)) }
        assertEquals(SecurityPolicy.TOKEN_INVALID.code, exception.code)
        assertEquals(401, exception.status)
    }

    @Test
    @DisplayName("정상 서명 토큰은 통과한다(테스트 토큰 생성이 맞는지 확인용)")
    fun validTokenPasses() {
        val claims = verifier().verifyOrThrow(AccessToken(signed(header(), payload())))
        assertEquals("u1", claims.subject)
    }

    @Test
    @DisplayName("base64url 이 아닌 조각 — 이전엔 IllegalArgumentException(→500), 이제 TOKEN_INVALID")
    fun nonBase64SegmentIsInvalid() {
        assertInvalid("!!!.@@@.###")
        assertInvalid("${header()}.${payload()}.***")
        // 한 글자 조각은 base64 로 해석될 수 없다
        assertInvalid("a.b.c")
    }

    @Test
    @DisplayName("JWT 가 아닌 문자열·JSON 이 아닌 헤더는 TOKEN_INVALID")
    fun notAJwtIsInvalid() {
        assertInvalid("garbage")
        assertInvalid("${segment("not-json")}.${payload()}.${segment("sig")}")
    }

    @Test
    @DisplayName("kid·ver 모양이 키 식별자가 아니면 키 조회 없이 TOKEN_INVALID")
    fun malformedKeyIdIsRejectedBeforeLookup() {
        val verifier = verifier()
        assertInvalid("${header(kid = "../sys/health")}.${payload()}.${segment("sig")}", verifier)
        assertInvalid("${header(kid = "{x}")}.${payload()}.${segment("sig")}", verifier)
        assertInvalid("${header(kid = "")}.${payload()}.${segment("sig")}", verifier)
        assertInvalid("${header(ver = "latest")}.${payload()}.${segment("sig")}", verifier)
        assertFalse(resolvedAliases.isNotEmpty(), "모양이 틀린 kid 로 키 저장소를 조회하면 안 된다")
    }

    @Test
    @DisplayName("설정 별칭과 다른 kid(refresh-token-sig 등)는 서명이 맞아도 키 조회 없이 TOKEN_INVALID")
    fun otherKeyAliasIsRejectedBeforeLookup() {
        val verifier = verifier()
        // refresh 키로 서명된 토큰 — 이전엔 kid 가 가리키는 키로 검증해 access 토큰으로 통과할 수 있었다
        assertInvalid(signed(header(kid = "refresh-token-sig"), payload()), verifier)
        assertInvalid(signed(header(kid = "unknown-key"), payload()), verifier)
        // 지원하지 않는 종류의 키를 가리키는 kid 도 여기서 끝난다(키 저장소까지 가지 않는다)
        assertInvalid(signed(header(kid = "some-ed25519-key"), payload()), verifier)
        assertTrue(resolvedAliases.isEmpty(), "설정 별칭이 아닌 kid 로 키 저장소를 조회하면 안 된다")
    }

    @Test
    @DisplayName("리졸버가 '없는 키(버전)'로 판정한 TOKEN_INVALID 는 그대로 전달된다")
    fun unknownKeyFromResolverIsInvalid() {
        val verifier = verifier { _, _ -> throw SecurityException(SecurityPolicy.TOKEN_INVALID) }
        assertInvalid("${header(ver = "999")}.${payload()}.${segment("sig")}", verifier)
    }

    @Test
    @DisplayName("키 저장소 장애는 SecurityException 으로 바꾸지 않는다 — 필터가 TOKEN_VERIFICATION_INTERNAL_ERROR(500)로 분류한다")
    fun keyStoreFailureIsNotMappedToClientError() {
        val failure = IllegalStateException("vault unreachable")
        val verifier = verifier { _, _ -> throw failure }
        val thrown = assertThrows<IllegalStateException> {
            verifier.verifyOrThrow(AccessToken("${header()}.${payload()}.${segment("sig")}"))
        }
        assertSame(failure, thrown)
        assertNotNull(resolvedAliases.singleOrNull())
    }

    @Test
    @DisplayName("서명이 틀린 토큰(같은 길이의 다른 키 서명)은 TOKEN_INVALID — 이전엔 verify() 결과를 버려서 통과했다")
    fun forgedSignatureIsInvalid() {
        val otherKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair().private
        assertInvalid(signed(header(), payload(), signingKey = otherKey))
        // 정상 토큰의 payload 만 바꿔치기(권한 상승 시도)
        val original = signed(header(), payload()).split(".")
        val tampered = segment("""{"jti":"j1","sub":"admin","iss":"Episode","aud":["web"],"iat":${Instant.now().epochSecond - 10},"exp":${Instant.now().epochSecond + 600},"prm":["ADMIN"]}""")
        assertInvalid("${original[0]}.$tampered.${original[2]}")
    }

    @Test
    @DisplayName("iss 가 다르거나 없으면 TOKEN_INVALID")
    fun wrongOrMissingIssuerIsInvalid() {
        assertInvalid(signed(header(), payload(iss = "Sample")))
        assertInvalid(signed(header(), payload(iss = "")))
        assertInvalid(signed(header(), payload(iss = null)))
    }

    @Test
    @DisplayName("typ 이 JWT 가 아니거나 alg 가 RS256 이 아니면 키 조회 없이 TOKEN_INVALID")
    fun wrongTypeOrAlgorithmIsInvalid() {
        val verifier = verifier()
        assertInvalid(signed(header(typ = "JWE"), payload()), verifier)
        assertInvalid(signed(header(alg = "HS256"), payload()), verifier)
        assertInvalid(signed(header(alg = "none"), payload()), verifier)
        assertInvalid(signed(header(alg = "ES256"), payload()), verifier)
        assertTrue(resolvedAliases.isEmpty())
    }

    @Test
    @DisplayName("기대 발급자·키 별칭 설정이 비어 있으면 생성에서 실패한다(기동 실패) — 검증을 건너뛰고 뜨지 않는다")
    fun missingConfigurationFailsFast() {
        fun build(keyAlias: String, issuers: List<String>) = JwtAccessTokenVerifier(
            headerName = "Authorization",
            scheme = "Bearer",
            keyAlias = keyAlias,
            expectedIssuers = issuers,
            serializer = JacksonSerializer(),
            keyResolver = object : AccessTokenVerificationKeyResolver {
                override fun resolve(keyAlias: String, keyVersion: String?) = error("unused")
            },
            revocationChecker = noRevocation,
        )
        assertThrows<IllegalArgumentException> { build("access-token-sig", emptyList()) }
        assertThrows<IllegalArgumentException> { build("access-token-sig", listOf(" ")) }
        assertThrows<IllegalArgumentException> { build("", listOf("Episode")) }
    }
}
