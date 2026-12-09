package com.miniredis.spring.service

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.concurrent.TimeUnit

@Service
class RedisCacheService(
    private val redisTemplate: StringRedisTemplate
) {

    fun ping(): String? =
        redisTemplate.connectionFactory?.connection?.use { connection ->
            connection.ping()
        }

    fun set(key: String, value: String) {
        redisTemplate.opsForValue().set(key, value)
    }

    fun setWithTtl(key: String, value: String, ttl: Duration) {
        redisTemplate.opsForValue().set(key, value, ttl)
    }

    fun expire(key: String, ttl: Duration): Boolean =
        redisTemplate.expire(key, ttl)

    fun getExpireSeconds(key: String): Long =
        redisTemplate.getExpire(key, TimeUnit.SECONDS)

    fun get(key: String): String? =
        redisTemplate.opsForValue().get(key)

    fun exists(key: String): Boolean =
        redisTemplate.hasKey(key)

    fun delete(key: String): Boolean =
        redisTemplate.delete(key)

    fun increment(key: String, delta: Long = 1L): Long? =
        if (delta == 1L) {
            redisTemplate.opsForValue().increment(key)
        } else {
            redisTemplate.opsForValue().increment(key, delta)
        }

    fun decrement(key: String, delta: Long = 1L): Long? =
        if (delta == 1L) {
            redisTemplate.opsForValue().decrement(key)
        } else {
            redisTemplate.opsForValue().decrement(key, delta)
        }

    fun hset(key: String, field: String, value: String) {
        redisTemplate.opsForHash<String, String>().put(key, field, value)
    }

    fun hget(key: String, field: String): String? =
        redisTemplate.opsForHash<String, String>().get(key, field)

    fun hgetAll(key: String): Map<String, String> =
        redisTemplate.opsForHash<String, String>().entries(key)

    fun hdel(key: String, vararg fields: String): Long =
        redisTemplate.opsForHash<String, String>().delete(key, *fields)

    fun rpush(key: String, vararg values: String): Long? =
        redisTemplate.opsForList().rightPushAll(key, *values)

    fun lpush(key: String, vararg values: String): Long? =
        redisTemplate.opsForList().leftPushAll(key, *values)

    fun lpop(key: String): String? =
        redisTemplate.opsForList().leftPop(key)

    fun rpop(key: String): String? =
        redisTemplate.opsForList().rightPop(key)

    fun lrange(key: String, start: Long, end: Long): List<String> =
        redisTemplate.opsForList().range(key, start, end).orEmpty()

    fun zadd(key: String, member: String, score: Double): Boolean =
        redisTemplate.opsForZSet().add(key, member, score) == true

    fun zrevrange(key: String, start: Long, end: Long): List<String> =
        redisTemplate.opsForZSet().reverseRange(key, start, end)?.toList().orEmpty()

    fun zrevrangeWithScores(key: String, start: Long, end: Long): List<Pair<String, Double>> =
        redisTemplate.opsForZSet().reverseRangeWithScores(key, start, end)
            ?.mapNotNull { tuple ->
                val value = tuple.value
                val score = tuple.score
                if (value != null && score != null) value to score else null
            }.orEmpty()

    fun zscore(key: String, member: String): Double? =
        redisTemplate.opsForZSet().score(key, member)

    fun zrank(key: String, member: String): Long? =
        redisTemplate.opsForZSet().rank(key, member)

    fun zrem(key: String, vararg members: String): Long =
        redisTemplate.opsForZSet().remove(key, *members) ?: 0L
}

