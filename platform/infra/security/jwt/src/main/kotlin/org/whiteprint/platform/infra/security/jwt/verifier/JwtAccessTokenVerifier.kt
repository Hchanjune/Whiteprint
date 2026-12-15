package org.whiteprint.platform.infra.security.jwt.verifier

import org.whiteprint.platform.core.kernel.serializer.Serializer
import org.whiteprint.platform.core.security.model.AccessToken
import org.whiteprint.platform.core.security.model.AccessTokenClaims
import org.whiteprint.platform.core.security.model.AccessTokenHeader
import org.whiteprint.platform.core.security.model.AccessTokenPayload
import org.whiteprint.platform.core.security.verifier.AccessTokenVerificationKeyResolver
import org.whiteprint.platform.core.security.verifier.RevocationChecker
import org.whiteprint.platform.core.security.policy.SecurityPolicy
import org.whiteprint.platform.core.security.verifier.AccessTokenVerifier
import org.whiteprint.platform.core.security.policy.SecurityException
import java.time.Instant

class JwtAccessTokenVerifier (
    override val headerName: String,
    override val scheme: String,
    /** access 토큰 서명 키 별칭(verifier `policy.key-alias`). 헤더 kid 가 이것과 다르면 조회 없이 거부한다. */
    private val keyAlias: String,
    /** 받아들일 발급자(verifier `policy.expected-issuers`). 비어 있으면 기동 시 실패한다 — 검증을 조용히 건너뛰지 않는다. */
    private val expectedIssuers: Collection<String>,
    private val serializer: Serializer,
    private val keyResolver: AccessTokenVerificationKeyResolver,
    private val revocationChecker: RevocationChecker,
): AccessTokenVerifier {

    init {
        // 설정이 빠지면 기동을 멈춘다 — 빈 값으로 떠서 발급자·키 확인을 건너뛰는 일이 없게
        require(keyAlias.isNotBlank()) { "access token verifier: keyAlias must not be blank" }
        require(expectedIssuers.isNotEmpty() && expectedIssuers.none { it.isBlank() }) {
            "access token verifier: expectedIssuers must not be empty (configure the expected issuer)"
        }
    }

    override fun verifyOrThrow(token: AccessToken): AccessTokenClaims {
        val now = Instant.now()
        val parts = token.value.split(".")

        if (parts.size != 3) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }

        val base64Header = parts[0]
        val base64Payload = parts[1]
        val base64Signature = parts[2]

        // base64url 이 아닌 조각은 클라이언트가 보낸 잘못된 토큰이다 — 401(TOKEN_INVALID)
        val headerBytes = TokenSegments.decodeOrThrow(base64Header)
        val payloadBytes = TokenSegments.decodeOrThrow(base64Payload)
        val signatureBytes = TokenSegments.decodeOrThrow(base64Signature)

        val header = try {
            serializer.deserializeFromBytes(headerBytes, AccessTokenHeader::class.java)
        } catch (_: Exception) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }

        // typ·alg 가 발급기가 쓰는 값(JWT·RS256)이 아니면 거부한다 — 검증은 RS256 고정이라 alg 를 바꿔 다른 방식으로 검증시킬 수 없게 둔다
        TokenSegments.assertHeaderType(header)
        // kid·ver 모양이 KMS 키 식별자가 아니면 조회하지 않는다. 없는 키를 가리키는 경우는 키 리졸버가 TOKEN_INVALID 로 바꾼다.
        // 키 저장소(KMS) 장애는 리졸버에서 그대로 올라가 필터에서 TOKEN_VERIFICATION_INTERNAL_ERROR(500) 로 남는다.
        TokenSegments.assertResolvableKeyId(header)
        // 다른 키(예: refresh-token-sig)로 서명된 토큰을 access 토큰으로 받지 않는다 — 두 토큰은 payload 모양이 같아 서명만으로는 구분되지 않는다
        TokenSegments.assertKeyAlias(header, keyAlias)

        val accessTokenVerificationKey = keyResolver.resolve(header.kid, header.ver)

        val signatureValid = try {
            val dataToVerify = "$base64Header.$base64Payload".toByteArray(Charsets.UTF_8)
            val signature = java.security.Signature.getInstance("SHA256withRSA")
            signature.initVerify(accessTokenVerificationKey.verifyKey)
            signature.update(dataToVerify)
            // verify 는 서명이 틀리면 예외가 아니라 false 를 돌려준다 — 결과를 반드시 본다(예전엔 버려서 위조 서명이 통과했다)
            signature.verify(signatureBytes)
        } catch (_: Exception) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }

        if (!signatureValid) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }

        val payload = try {
            serializer.deserializeFromBytes(payloadBytes, AccessTokenPayload::class.java)
        } catch (_: Exception) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }



        if (Instant.ofEpochSecond(payload.iat).isAfter(now)) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }

        if (Instant.ofEpochSecond(payload.exp).isBefore(now)) {
            throw SecurityException(SecurityPolicy.TOKEN_EXPIRED)
        }

        // 다른 발급자가 같은 키로 서명했더라도(키 공유·설정 실수) 받지 않는다
        if (payload.iss !in expectedIssuers) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }

//        if (expectedAudience !in payload.aud) {
//            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
//        }

        val accessTokenClaims = try {
            AccessTokenClaims(
                tokenId = payload.jti,
                subject = payload.sub,
                issuer = payload.iss,
                audience = payload.aud,
                issuedAt = Instant.ofEpochSecond(payload.iat),
                expiresAt = Instant.ofEpochSecond(payload.exp),
                permissions = payload.prm
            )
        } catch (_: Exception) {
            throw SecurityException(SecurityPolicy.TOKEN_CLAIM_INVALID)
        }

        revocationChecker.assertNotRevoked(accessTokenClaims)

        return accessTokenClaims
    }

}