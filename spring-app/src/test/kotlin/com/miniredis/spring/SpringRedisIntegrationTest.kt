package com.miniredis.spring

import com.miniredis.server.MiniRedisServer
import com.miniredis.spring.service.ProductCatalogService
import com.miniredis.spring.service.RedisCacheService
import com.miniredis.spring.service.RedisLockService
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest
class SpringRedisIntegrationTest {

    @Autowired
    private lateinit var redisCacheService: RedisCacheService

    @Autowired
    private lateinit var redisLockService: RedisLockService

    @Autowired
    private lateinit var productCatalogService: ProductCatalogService

    @Test
    @DisplayName("스프링 부트가 직접 만든 MiniRedisServer에 연결되어 PING-PONG을 주고받는다")
    fun springPingToMiniRedis() {
        val pong = redisCacheService.ping()
        assertEquals("PONG", pong)
    }

    @Test
    @DisplayName("StringRedisTemplate을 통해 한글 및 문자열 데이터를 저장하고 조회할 수 있다")
    fun setAndGetWithStringRedisTemplate() {
        redisCacheService.set("user:1:name", "사쿠라지마 마이")
        redisCacheService.set("spring:greeting", "Hello MiniRedis from Spring Boot!")

        assertEquals("사쿠라지마 마이", redisCacheService.get("user:1:name"))
        assertEquals("Hello MiniRedis from Spring Boot!", redisCacheService.get("spring:greeting"))
        assertNull(redisCacheService.get("user:999:name"))
    }

    @Test
    @DisplayName("StringRedisTemplate으로 키 존재 여부 확인(EXISTS) 및 삭제(DEL)가 정상 동작한다")
    fun existsAndDeleteWithStringRedisTemplate() {
        val key = "session:token:abc"
        redisCacheService.set(key, "secret-jwt-token")

        assertTrue(redisCacheService.exists(key))
        assertTrue(redisCacheService.delete(key))
        assertFalse(redisCacheService.exists(key))
        assertNull(redisCacheService.get(key))
    }

    @Test
    @DisplayName("StringRedisTemplate의 increment와 decrement로 카운터를 원자적으로 증감시킬 수 있다")
    fun incrementAndDecrementWithStringRedisTemplate() {
        val key = "article:100:views"
        redisCacheService.delete(key)

        assertEquals(1L, redisCacheService.increment(key))
        assertEquals(2L, redisCacheService.increment(key))
        assertEquals(12L, redisCacheService.increment(key, 10L))
        assertEquals(11L, redisCacheService.decrement(key))
        assertEquals(6L, redisCacheService.decrement(key, 5L))
        assertEquals("6", redisCacheService.get(key))
    }

    @Test
    @DisplayName("StringRedisTemplate으로 TTL(유효기간)이 있는 데이터를 저장하고 만료 후 자동 삭제되는 것을 확인한다")
    fun ttlAndExpirationWithStringRedisTemplate() {
        val key = "auth:sms:code"
        redisCacheService.setWithTtl(key, "778899", Duration.ofMillis(300))

        assertEquals("778899", redisCacheService.get(key))
        assertTrue(redisCacheService.getExpireSeconds(key) >= 0L)

        // 400ms 대기 후 만료 확인
        Thread.sleep(400)
        assertNull(redisCacheService.get(key))
    }

    @Test
    @DisplayName("StringRedisTemplate의 opsForHash로 객체 필드를 저장, 조회, 삭제할 수 있다")
    fun hashOperationsWithStringRedisTemplate() {
        val key = "spring:user:profile:1"
        redisCacheService.delete(key)

        redisCacheService.hset(key, "name", "마이")
        redisCacheService.hset(key, "role", "ADMIN")

        assertEquals("마이", redisCacheService.hget(key, "name"))
        assertEquals(mapOf("name" to "마이", "role" to "ADMIN"), redisCacheService.hgetAll(key))
        assertEquals(1L, redisCacheService.hdel(key, "role"))
        assertNull(redisCacheService.hget(key, "role"))
    }

    @Test
    @DisplayName("StringRedisTemplate의 opsForList로 큐 삽입, 범위 조회, 추출이 정상 동작한다")
    fun listOperationsWithStringRedisTemplate() {
        val key = "spring:task:queue"
        redisCacheService.delete(key)

        assertEquals(2L, redisCacheService.rpush(key, "task1", "task2"))
        assertEquals(3L, redisCacheService.lpush(key, "urgent"))
        assertEquals(listOf("urgent", "task1", "task2"), redisCacheService.lrange(key, 0, -1))
        assertEquals("urgent", redisCacheService.lpop(key))
        assertEquals("task2", redisCacheService.rpop(key))
    }

    @Test
    @DisplayName("StringRedisTemplate의 setIfAbsent(SET NX PX)로 5개 스레드가 동시 경합해도 단 1개만 분산 락을 획득한다")
    fun distributedLockContentionWithSpring() {
        val lockKey = "lock:coupon:100"
        redisCacheService.delete(lockKey)

        val workerCount = 5
        val startGate = CountDownLatch(1)
        val doneLatch = CountDownLatch(workerCount)
        val acquiredCount = AtomicInteger(0)
        var winnerId: String? = null

        val workers = (1..workerCount).map { idx ->
            thread(start = true) {
                val ownerId = "worker-$idx"
                startGate.await()
                if (redisLockService.tryLock(lockKey, ownerId, Duration.ofSeconds(5))) {
                    acquiredCount.incrementAndGet()
                    winnerId = ownerId
                }
                doneLatch.countDown()
            }
        }

        startGate.countDown()
        doneLatch.await()
        workers.forEach { it.join() }

        assertEquals(1, acquiredCount.get())
        val owner = requireNotNull(winnerId)

        // 다른 소유자는 락을 해제할 수 없고, 락 획득자 본인만 해제 가능
        assertFalse(redisLockService.unlock(lockKey, "intruder"))
        assertTrue(redisLockService.unlock(lockKey, owner))

        // 해제 후에는 새 요청이 다시 락을 획득할 수 있음
        assertTrue(redisLockService.tryLock(lockKey, "next-worker", Duration.ofSeconds(5)))
    }

    @Test
    @DisplayName("StringRedisTemplate의 opsForZSet으로 실시간 랭킹 보드를 등록하고 상위 순위를 조회할 수 있다")
    fun leaderboardWithOpsForZSet() {
        val key = "spring:game:leaderboard"
        redisCacheService.delete(key)

        assertTrue(redisCacheService.zadd(key, "player-a", 120.0))
        assertTrue(redisCacheService.zadd(key, "player-b", 350.0))
        assertTrue(redisCacheService.zadd(key, "player-c", 240.0))

        assertEquals(listOf("player-b", "player-c"), redisCacheService.zrevrange(key, 0, 1))
        assertEquals(
            listOf("player-b" to 350.0, "player-c" to 240.0, "player-a" to 120.0),
            redisCacheService.zrevrangeWithScores(key, 0, -1)
        )
        assertEquals(240.0, redisCacheService.zscore(key, "player-c"))
        assertEquals(1L, redisCacheService.zrank(key, "player-c"))
        assertEquals(1L, redisCacheService.zrem(key, "player-a"))
    }

    @Test
    @DisplayName("@Cacheable 호출 시 최초 1회만 원본 로직이 실행되고 이후에는 MiniRedis 캐시에서 반환되며 @CacheEvict로 무효화된다")
    fun springCacheableAndCacheEvictWithMiniRedis() {
        val productId = "laptop-2026"
        val cacheKey = "products::$productId"
        redisCacheService.delete(cacheKey)
        productCatalogService.resetLookupCount()

        assertEquals("Product-$productId", productCatalogService.findProductName(productId))
        assertEquals(1, productCatalogService.getLookupCount())
        assertTrue(redisCacheService.exists(cacheKey))

        // 두 번째 호출은 MiniRedis 캐시 히트로 원본 메서드를 실행하지 않음
        assertEquals("Product-$productId", productCatalogService.findProductName(productId))
        assertEquals(1, productCatalogService.getLookupCount())

        // @CacheEvict 호출 시 MiniRedis에서 캐시 키 삭제
        productCatalogService.evictProduct(productId)
        assertFalse(redisCacheService.exists(cacheKey))

        // 캐시 삭제 후 다시 호출하면 원본 메서드가 재실행됨
        assertEquals("Product-$productId", productCatalogService.findProductName(productId))
        assertEquals(2, productCatalogService.getLookupCount())
    }

    companion object {
        private val miniRedisServer = MiniRedisServer(port = 0)
        private var serverThread: Thread? = null

        @Synchronized
        private fun ensureServerStarted() {
            if (miniRedisServer.isRunning) return
            serverThread = thread(start = true, isDaemon = true) {
                miniRedisServer.start()
            }
            while (!miniRedisServer.isRunning) {
                Thread.sleep(10)
            }
        }

        @JvmStatic
        @BeforeAll
        fun startMiniRedis() {
            ensureServerStarted()
        }

        @JvmStatic
        @AfterAll
        fun stopMiniRedis() {
            miniRedisServer.stop()
            serverThread?.join(1000)
        }

        @JvmStatic
        @DynamicPropertySource
        fun registerRedisProperties(registry: DynamicPropertyRegistry) {
            ensureServerStarted()
            registry.add("spring.data.redis.host") { "127.0.0.1" }
            registry.add("spring.data.redis.port") { miniRedisServer.boundPort }
        }
    }
}
