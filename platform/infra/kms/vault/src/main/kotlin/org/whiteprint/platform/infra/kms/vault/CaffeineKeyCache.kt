package org.whiteprint.platform.infra.kms.vault

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import org.whiteprint.platform.core.kms.model.KeyBundle
import org.whiteprint.platform.core.kms.model.KeyId
import org.whiteprint.platform.core.kms.model.KeySide
import org.whiteprint.platform.core.kms.service.KeyCache
import java.util.concurrent.TimeUnit

/**
 * @param missingExpiresAfterWriteSeconds "없는 키" 를 기억하는 시간. 지나면 다시 KMS 에 묻는다 — 나중에 만들어진 키(버전)는
 *   길어야 이 시간 뒤에 보인다. 0 이하면 기억하지 않는다.
 */
class CaffeineKeyCache(
    expiresAfterWriteMinutes: Long = 60,
    maximumSize: Long = 1000,
    missingExpiresAfterWriteSeconds: Long = DEFAULT_MISSING_EXPIRES_AFTER_WRITE_SECONDS,
) : KeyCache {

    companion object {
        const val DEFAULT_MISSING_EXPIRES_AFTER_WRITE_SECONDS = 30L
    }

    private data class CacheKey(
        val keyId: KeyId,
        val side: KeySide,
    )

    private val bundleCache: Cache<CacheKey, KeyBundle> = Caffeine.newBuilder()
        .expireAfterWrite(expiresAfterWriteMinutes, TimeUnit.MINUTES)
        .maximumSize(maximumSize)
        .build()

    // 크기 상한을 둔다 — 서로 다른 없는 kid·ver 를 계속 보내도 메모리가 늘지 않게
    private val missingCache: Cache<CacheKey, Boolean>? =
        if (missingExpiresAfterWriteSeconds > 0) {
            Caffeine.newBuilder()
                .expireAfterWrite(missingExpiresAfterWriteSeconds, TimeUnit.SECONDS)
                .maximumSize(maximumSize)
                .build()
        } else {
            null
        }

    override fun getBundle(
        keyId: KeyId,
        side: KeySide
    ): KeyBundle? {
        return bundleCache.getIfPresent(CacheKey(keyId, side))
    }

    override fun putBundle(
        side: KeySide,
        bundle: KeyBundle
    ) {
        bundleCache.put(CacheKey(bundle.metadata.keyId, side), bundle)
        missingCache?.invalidate(CacheKey(bundle.metadata.keyId, side))
    }

    override fun isMissing(keyId: KeyId, side: KeySide): Boolean =
        missingCache?.getIfPresent(CacheKey(keyId, side)) == true

    override fun putMissing(keyId: KeyId, side: KeySide) {
        missingCache?.put(CacheKey(keyId, side), true)
    }

    override fun evict(keyId: KeyId) {
        val keysToRemove = bundleCache.asMap().keys.filter { it.keyId.alias == keyId.alias }
        bundleCache.invalidateAll(keysToRemove)
        missingCache?.let { cache ->
            cache.invalidateAll(cache.asMap().keys.filter { it.keyId.alias == keyId.alias })
        }
    }

    override fun clear() {
        bundleCache.invalidateAll()
        missingCache?.invalidateAll()
    }


}