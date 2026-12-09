package com.miniredis.server.storage

import org.junit.jupiter.api.DisplayName
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RedisDatabaseTest {
    private var currentTimeMillis: Long = 1_000_000L
    private lateinit var database: RedisDatabase

    @BeforeTest
    fun setUp() {
        currentTimeMillis = 1_000_000L
        database = RedisDatabase(clock = { currentTimeMillis })
    }

    @Test
    @DisplayName("키와 값을 저장하고 조회할 수 있으며 없는 키는 null을 반환한다")
    fun setAndGet() {
        database.set("username", "ydbb")
        assertEquals("ydbb", database.get("username"))

        // 덮어쓰기 확인
        database.set("username", "kotlin-redis")
        assertEquals("kotlin-redis", database.get("username"))

        // 존재하지 않는 키 조회
        assertNull(database.get("non-existent"))
    }

    @Test
    @DisplayName("여러 키를 삭제할 때 실제로 존재하여 삭제된 키의 개수만 반환한다")
    fun deleteKeys() {
        database.set("k1", "v1")
        database.set("k2", "v2")

        val deletedCount = database.del(listOf("k1", "k2", "k3"))
        assertEquals(2L, deletedCount)
        assertNull(database.get("k1"))
        assertNull(database.get("k2"))
    }

    @Test
    @DisplayName("전달한 키 목록 중 존재하는 키의 개수를 정확히 반환한다")
    fun existsKeys() {
        database.set("k1", "v1")
        database.set("k2", "v2")

        val existingCount = database.exists(listOf("k1", "k2", "k3"))
        assertEquals(2L, existingCount)
    }

    @Test
    @DisplayName("키에 TTL을 설정하고 만료 시간이 지나서 조회하면 소극적 만료(Lazy Expiration)에 의해 삭제되고 null을 반환한다")
    fun lazyExpirationOnGetAndTtl() {
        database.set("code", "123456")
        assertEquals(-1L, database.ttl("code")) // 만료 시간이 없는 키는 -1
        assertEquals(-2L, database.ttl("unknown")) // 존재하지 않는 키는 -2

        // 10초 만료 설정
        assertTrue(database.expire("code", 10L))
        assertEquals(10L, database.ttl("code"))
        assertEquals(10_000L, database.pttl("code"))

        // 5초 경과 시점: 아직 유효함
        currentTimeMillis += 5_000L
        assertEquals("123456", database.get("code"))
        assertEquals(5L, database.ttl("code"))

        // 추가로 5초 경과 (총 10초 경과): 만료 시점 도달!
        currentTimeMillis += 5_000L
        assertNull(database.get("code"))
        assertEquals(-2L, database.ttl("code"))
        assertEquals(0L, database.exists(listOf("code")))
    }

    @Test
    @DisplayName("PERSIST나 일반 SET으로 덮어쓰면 기존에 설정된 TTL이 해제된다")
    fun persistAndOverwriteClearsTtl() {
        database.set("token", "abc", ttlMillis = 20_000L)
        assertEquals(20L, database.ttl("token"))

        // PERSIST로 만료 시간 해제
        assertTrue(database.persist("token"))
        assertEquals(-1L, database.ttl("token"))
        assertFalse(database.persist("token")) // 이미 TTL이 없으므로 false

        // 다시 TTL이 있는 상태로 저장 후 일반 SET으로 덮어쓰면 TTL이 사라져야 함
        database.set("token", "abc", ttlMillis = 20_000L)
        database.set("token", "xyz")
        assertEquals(-1L, database.ttl("token"))
    }

    @Test
    @DisplayName("적극적 만료(Active Expiration) 사이클이 실행되면 조회하지 않은 만료 키들도 메모리에서 자동 삭제된다")
    fun activeExpirationCleansUpUnusedExpiredKeys() {
        database.set("temp:1", "v1", ttlMillis = 1_000L)
        database.set("temp:2", "v2", ttlMillis = 1_000L)
        database.set("permanent", "v3")

        assertEquals(3, database.size())

        // 1초 경과 후 아무도 GET을 호출하지 않은 상태에서 activeExpireCycle 실행
        currentTimeMillis += 1_000L
        val purgedCount = database.activeExpireCycle()

        assertEquals(2, purgedCount)
        assertEquals(1, database.size())
        assertEquals("v3", database.get("permanent"))
    }

    @Test
    @DisplayName("Hash 자료구조에 필드를 저장, 조회, 삭제하고 모든 필드가 삭제되면 키가 제거된다")
    fun hashOperationsAndAutoCleanup() {
        val added = database.hset("user:1", listOf("name" to "마이", "role" to "ADMIN"))
        assertEquals(2L, added)

        val addedOnUpdate = database.hset("user:1", listOf("role" to "SUPER_ADMIN", "age" to "20"))
        assertEquals(1L, addedOnUpdate)
        assertEquals("SUPER_ADMIN", database.hget("user:1", "role"))
        assertEquals(
            listOf("name", "마이", "role", "SUPER_ADMIN", "age", "20"),
            database.hgetAll("user:1")
        )

        assertEquals(2L, database.hdel("user:1", listOf("name", "age", "unknown")))
        assertEquals(1L, database.exists(listOf("user:1")))

        assertEquals(1L, database.hdel("user:1", listOf("role")))
        assertEquals(0L, database.exists(listOf("user:1")))
    }

    @Test
    @DisplayName("서로 다른 자료구조 명령어로 같은 키에 접근하면 RedisWrongTypeException이 발생한다")
    fun wrongTypeThrowsException() {
        database.set("stringKey", "hello")
        assertFailsWith<RedisWrongTypeException> {
            database.hset("stringKey", listOf("field" to "val"))
        }

        database.hset("hashKey", listOf("field" to "val"))
        assertFailsWith<RedisWrongTypeException> {
            database.get("hashKey")
        }
    }

    @Test
    @DisplayName("List 자료구조의 양방향 삽입, 추출, 음수 인덱스 범위 조회 및 빈 리스트 자동 삭제가 동작한다")
    fun listOperationsAndNegativeRange() {
        assertEquals(2L, database.rpush("queue", listOf("job1", "job2")))
        assertEquals(4L, database.lpush("queue", listOf("job0", "urgent")))
        assertEquals(4L, database.llen("queue"))

        assertEquals(listOf("urgent", "job0", "job1", "job2"), database.lrange("queue", 0, -1))
        assertEquals(listOf("job1", "job2"), database.lrange("queue", -2, -1))
        assertEquals(emptyList(), database.lrange("queue", 10, 20))

        assertEquals("urgent", database.lpop("queue"))
        assertEquals("job2", database.rpop("queue"))
        assertEquals("job0", database.lpop("queue"))
        assertEquals("job1", database.rpop("queue"))
        assertNull(database.lpop("queue"))
        assertEquals(0L, database.exists(listOf("queue")))
    }

    @Test
    @DisplayName("SET 조건부 옵션(NX, XX)은 키 존재 여부와 만료 상태에 따라 저장을 허용하거나 거절한다")
    fun conditionalSetNxAndXx() {
        assertTrue(database.set("lock:order", "owner-1", ttlMillis = 1_000L, condition = SetCondition.ONLY_IF_ABSENT))
        assertFalse(database.set("lock:order", "owner-2", ttlMillis = 1_000L, condition = SetCondition.ONLY_IF_ABSENT))
        assertEquals("owner-1", database.get("lock:order"))

        // 만료 시점이 지나면 키가 없는 것으로 간주되어 NX가 다시 성공해야 함
        currentTimeMillis += 1_000L
        assertTrue(database.set("lock:order", "owner-2", ttlMillis = 5_000L, condition = SetCondition.ONLY_IF_ABSENT))
        assertEquals("owner-2", database.get("lock:order"))

        // XX는 키가 존재할 때만 덮어쓰고, 없는 키에는 실패함
        assertTrue(database.set("lock:order", "owner-3", condition = SetCondition.ONLY_IF_EXISTS))
        assertEquals("owner-3", database.get("lock:order"))
        assertFalse(database.set("lock:missing", "owner-3", condition = SetCondition.ONLY_IF_EXISTS))
    }

    @Test
    @DisplayName("Sorted Set은 점수 오름차순과 동점 시 사전순으로 정렬하고 점수 갱신 및 삭제 후 자동 정리가 동작한다")
    fun sortedSetOperationsAndTieBreaking() {
        assertEquals(
            3L,
            database.zadd("ranking", listOf(100.0 to "bob", 100.0 to "alice", 250.5 to "charlie"))
        )
        // 동점(100.0)이면 사전순으로 alice가 bob보다 앞선다
        assertEquals(
            listOf("alice" to 100.0, "bob" to 100.0, "charlie" to 250.5),
            database.zrange("ranking", 0, -1)
        )
        assertEquals(0L, database.zrank("ranking", "alice"))
        assertEquals(1L, database.zrank("ranking", "bob"))
        assertEquals(250.5, database.zscore("ranking", "charlie"))

        // 기존 멤버(bob)의 점수를 300.0으로 갱신하면 추가 개수는 0이고 1등으로 올라간다
        assertEquals(0L, database.zadd("ranking", listOf(300.0 to "bob")))
        assertEquals(
            listOf("bob" to 300.0, "charlie" to 250.5),
            database.zrange("ranking", 0, 1, reverse = true)
        )

        // 모든 멤버 삭제 시 키도 함께 정리된다
        assertEquals(3L, database.zrem("ranking", listOf("alice", "bob", "charlie", "ghost")))
        assertEquals(0L, database.exists(listOf("ranking")))
    }
}

