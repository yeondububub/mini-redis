package com.miniredis.spring.service

import org.springframework.cache.annotation.CacheEvict
import org.springframework.cache.annotation.Cacheable
import org.springframework.stereotype.Service
import java.util.concurrent.atomic.AtomicInteger

@Service
class ProductCatalogService {
    private val lookupCounter = AtomicInteger(0)

    @Cacheable(cacheNames = ["products"], key = "#productId")
    fun findProductName(productId: String): String {
        lookupCounter.incrementAndGet()
        return "Product-$productId"
    }

    @CacheEvict(cacheNames = ["products"], key = "#productId")
    fun evictProduct(productId: String) {
        // Spring AOP 프록시가 MiniRedis에서 products::<productId> 키를 삭제합니다.
    }

    fun getLookupCount(): Int = lookupCounter.get()

    fun resetLookupCount() {
        lookupCounter.set(0)
    }
}
