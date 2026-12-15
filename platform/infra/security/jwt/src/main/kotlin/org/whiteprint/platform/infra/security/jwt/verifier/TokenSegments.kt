package org.whiteprint.platform.infra.security.jwt.verifier

import org.whiteprint.platform.core.security.model.TokenHeader
import org.whiteprint.platform.core.security.policy.SecurityException
import org.whiteprint.platform.core.security.policy.SecurityPolicy
import java.util.Base64

/**
 * 토큰 문자열(클라이언트 입력)을 검증 전에 해석하는 공통 처리 — Access/Refresh 검증기가 같이 쓴다.
 *
 * 여기서 걸리는 건 전부 **클라이언트가 보낸 토큰이 잘못된 것**이라 `TOKEN_INVALID`(401) 로 끝낸다.
 * 그냥 두면 `IllegalArgumentException` 등이 그대로 올라가 필터에서 `TOKEN_VERIFICATION_INTERNAL_ERROR`(500) 로 분류된다.
 */
internal object TokenSegments {

    private val decoder = Base64.getUrlDecoder()

    // 발급기는 Vault transit 키 별칭·버전을 그대로 kid·ver 에 싣는다(별칭 예: access-token-sig, 버전: 정수).
    // kid 는 KMS 조회 경로의 한 마디로 들어가므로 '/'·'{' 같은 문자는 조회 전에 막는다 — 엉뚱한 경로 조회·템플릿 해석 오류(500)를 막는다.
    private val KEY_ALIAS_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")
    private val KEY_VERSION_PATTERN = Regex("^[0-9]+$")

    // 발급기(JwtTokenProvider)가 쓰는 값. 검증기는 SHA256withRSA 고정이라 alg 도 RS256 만 받는다
    private const val TOKEN_TYPE = "JWT"
    private const val ALGORITHM = "RS256"

    fun decodeOrThrow(segment: String): ByteArray =
        try {
            decoder.decode(segment)
        } catch (_: IllegalArgumentException) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }

    fun assertHeaderType(header: TokenHeader) {
        if (header.typ != TOKEN_TYPE || header.alg != ALGORITHM) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }
    }

    fun assertResolvableKeyId(header: TokenHeader) {
        if (!KEY_ALIAS_PATTERN.matches(header.kid) || !KEY_VERSION_PATTERN.matches(header.ver)) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }
    }

    fun assertKeyAlias(header: TokenHeader, expectedKeyAlias: String) {
        if (header.kid != expectedKeyAlias) {
            throw SecurityException(SecurityPolicy.TOKEN_INVALID)
        }
    }
}
