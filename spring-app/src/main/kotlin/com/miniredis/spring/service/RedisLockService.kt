package com.miniredis.spring.service

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import java.time.Duration

@Service
class RedisLockService(
    private val redisTemplate: StringRedisTemplate
) {

    fun tryLock(lockKey: String, ownerId: String, ttl: Duration): Boolean =
        redisTemplate.opsForValue().setIfAbsent(lockKey, ownerId, ttl) == true

    fun unlock(lockKey: String, ownerId: String): Boolean {
        val currentOwner = redisTemplate.opsForValue().get(lockKey)
        if (currentOwner != ownerId) {
            return false
        }
        return redisTemplate.delete(lockKey)
    }
}
