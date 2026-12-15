package org.whiteprint.platform.infra.kms.vault

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.vault.VaultException
import org.springframework.vault.core.VaultOperations
import org.springframework.vault.core.VaultTransitOperations
import org.springframework.vault.support.VaultTransitKey
import org.whiteprint.platform.core.kms.model.KeyId
import org.whiteprint.platform.core.kms.model.KeySide
import org.whiteprint.platform.core.kms.policy.KmsException
import org.whiteprint.platform.core.kms.policy.KmsPolicy
import java.lang.reflect.Proxy

/**
 * 없는 키·없는 버전은 KEY_NOT_FOUND(“없음”)로, Vault 연결 실패는 KmsException 이 아닌 원래 예외로 올라오는지 확인한다.
 * 검증기 쪽 리졸버가 KEY_NOT_FOUND 만 클라이언트 오류(401)로 바꾸므로 이 구분이 맞아야 한다.
 */
class VaultKeyMaterialProviderTest {

    private inline fun <reified T> stub(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            answer(method.name)
        } as T

    private var vaultCalls = 0

    private fun provider(
        keyCache: CaffeineKeyCache = CaffeineKeyCache(),
        getKey: () -> VaultTransitKey?,
    ): VaultKeyMaterialProvider {
        val transit = stub<VaultTransitOperations> { name ->
            if (name == "getKey") { vaultCalls++; getKey() } else throw UnsupportedOperationException(name)
        }
        val vault = stub<VaultOperations> { name ->
            if (name == "opsForTransit") transit else throw UnsupportedOperationException(name)
        }
        return VaultKeyMaterialProvider(vault, keyCache, "transit")
    }

    // 버전 "1" 만 있는 RSA 키 응답
    private val rsaKeyWithVersion1 = stub<VaultTransitKey> { name ->
        when (name) {
            "getKeys" -> mapOf("1" to mapOf("public_key" to "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----"))
            "getType" -> "rsa-2048"
            "getLatestVersion" -> 1
            "getMinDecryptionVersion", "getMinEncryptionVersion" -> 0
            "isExportable", "isDeletionAllowed", "supportsDecryption", "supportsDerivation", "supportsEncryption", "supportsSigning" -> false
            "getName" -> "access-token-sig"
            else -> null
        }
    }

    @Test
    @DisplayName("Vault 에 없는 키(getKey = null) → KEY_NOT_FOUND (이전: KMS_EXTERNAL_ERROR)")
    fun unknownAliasIsKeyNotFound() {
        val exception = assertThrows<KmsException> {
            provider { null }.getKeyBundle(KeyId("unknown-key", "1"), KeySide.PUBLIC)
        }
        assertEquals(KmsPolicy.KEY_NOT_FOUND, exception.policy)
    }

    @Test
    @DisplayName("키는 있는데 없는 버전 → KEY_NOT_FOUND (이전: KMS_EXTERNAL_ERROR)")
    fun unknownVersionIsKeyNotFound() {
        val exception = assertThrows<KmsException> {
            provider { rsaKeyWithVersion1 }.getKeyBundle(KeyId("access-token-sig", "99"), KeySide.PUBLIC)
        }
        assertEquals(KmsPolicy.KEY_NOT_FOUND, exception.policy)
    }

    @Test
    @DisplayName("Vault 연결 실패는 KEY_NOT_FOUND 로 바꾸지 않고 그대로 올린다")
    fun vaultFailurePropagates() {
        val failure = VaultException("I/O error: Connection refused")
        val thrown = assertThrows<VaultException> {
            provider { throw failure }.getKeyBundle(KeyId("access-token-sig", "1"), KeySide.PUBLIC)
        }
        assertSame(failure, thrown)
    }

    @Test
    @DisplayName("없는 키는 기억하는 동안 Vault 를 다시 부르지 않는다(네거티브 캐시)")
    fun missingKeyIsRemembered() {
        val provider = provider { null }
        repeat(5) {
            assertThrows<KmsException> { provider.getKeyBundle(KeyId("unknown-key", "1"), KeySide.PUBLIC) }
                .also { assertEquals(KmsPolicy.KEY_NOT_FOUND, it.policy) }
        }
        assertEquals(1, vaultCalls)
    }

    @Test
    @DisplayName("기억 시간이 지나면 다시 묻는다 — 나중에 만들어진 키(버전)가 보인다")
    fun missingKeyExpires() {
        var exists = false
        val provider = provider(CaffeineKeyCache(missingExpiresAfterWriteSeconds = 1)) { if (exists) rsaKeyWithVersion1 else null }
        val keyId = KeyId("access-token-sig", "1")
        assertThrows<KmsException> { provider.getKeyBundle(keyId, KeySide.PUBLIC) }

        exists = true // 다른 곳에서 키가 만들어졌다
        assertThrows<KmsException> { provider.getKeyBundle(keyId, KeySide.PUBLIC) } // 아직 기억 중
        assertEquals(1, vaultCalls)

        Thread.sleep(1_200)
        assertEquals("1", provider.getKeyBundle(keyId, KeySide.PUBLIC).material!!.keyId.version)
        assertEquals(2, vaultCalls)
    }

    @Test
    @DisplayName("evict(키 생성·회전 직후 호출)는 그 별칭의 '없는 키' 기억도 지운다")
    fun evictClearsMissing() {
        var exists = false
        val cache = CaffeineKeyCache()
        val provider = provider(cache) { if (exists) rsaKeyWithVersion1 else null }
        val keyId = KeyId("access-token-sig", "1")
        assertThrows<KmsException> { provider.getKeyBundle(keyId, KeySide.PUBLIC) }

        exists = true
        cache.evict(KeyId("access-token-sig", null))
        assertEquals("1", provider.getKeyBundle(keyId, KeySide.PUBLIC).material!!.keyId.version)
    }

    @Test
    @DisplayName("Vault 장애는 기억하지 않는다 — 다음 요청은 다시 Vault 에 묻는다")
    fun vaultFailureIsNotRemembered() {
        val provider = provider { throw VaultException("Connection refused") }
        repeat(3) {
            assertThrows<VaultException> { provider.getKeyBundle(KeyId("access-token-sig", "1"), KeySide.PUBLIC) }
        }
        assertEquals(3, vaultCalls)
    }
}
