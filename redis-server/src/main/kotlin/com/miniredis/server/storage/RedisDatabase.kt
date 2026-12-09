package com.miniredis.server.storage

import java.util.TreeSet

class RedisWrongTypeException :
    RuntimeException("WRONGTYPE Operation against a key holding the wrong kind of value")

enum class SetCondition {
    ALWAYS,
    ONLY_IF_ABSENT,
    ONLY_IF_EXISTS
}

/**
 * Key-Value 데이터를 메모리에서 관리하는 핵심 저장소.
 * 싱글 스레드 이벤트 루프에서 순차적으로 호출되므로 별도의 락이나 ConcurrentHashMap 없이
 * 일반 HashMap만으로도 동시성 안전(Thread-safe)과 원자성(Atomicity)이 보장됩니다.
 */
class RedisDatabase(
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private data class ZSetEntry(val member: String, val score: Double) : Comparable<ZSetEntry> {
        override fun compareTo(other: ZSetEntry): Int {
            val scoreComparison = score.compareTo(other.score)
            return if (scoreComparison != 0) scoreComparison else member.compareTo(other.member)
        }
    }

    private sealed interface RedisValue {
        data class StringVal(val value: String) : RedisValue
        data class HashVal(val fields: LinkedHashMap<String, String> = LinkedHashMap()) : RedisValue
        data class ListVal(val items: ArrayDeque<String> = ArrayDeque()) : RedisValue
        data class ZSetVal(
            val scores: HashMap<String, Double> = HashMap(),
            val sorted: TreeSet<ZSetEntry> = TreeSet()
        ) : RedisValue
    }

    private val store = HashMap<String, RedisValue>()
    private val expires = HashMap<String, Long>()

    /**
     * 지정한 키에 문자열 값을 저장합니다. 이미 존재하는 키라면 타입에 관계없이 덮어씁니다.
     * [ttlMillis]가 지정되면 만료 시간을 설정하고, 지정되지 않으면 기존 만료 설정을 해제합니다.
     * [condition] 조건을 만족해 실제로 저장이 수행되면 true, 조건 불충족으로 건너뛰면 false를 반환합니다.
     */
    fun set(
        key: String,
        value: String,
        ttlMillis: Long? = null,
        condition: SetCondition = SetCondition.ALWAYS
    ): Boolean {
        purgeIfExpired(key)

        when (condition) {
            SetCondition.ONLY_IF_ABSENT -> if (store.containsKey(key)) return false
            SetCondition.ONLY_IF_EXISTS -> if (!store.containsKey(key)) return false
            SetCondition.ALWAYS -> Unit
        }

        if (ttlMillis != null) {
            if (ttlMillis <= 0L) {
                store.remove(key)
                expires.remove(key)
                return true
            }
            store[key] = RedisValue.StringVal(value)
            expires[key] = clock() + ttlMillis
        } else {
            store[key] = RedisValue.StringVal(value)
            expires.remove(key)
        }
        return true
    }

    /**
     * 지정한 키의 문자열 값을 조회합니다. 만료되었거나 존재하지 않으면 null을 반환합니다.
     */
    fun get(key: String): String? {
        purgeIfExpired(key)
        return when (val entry = store[key]) {
            null -> null
            is RedisValue.StringVal -> entry.value
            else -> throw RedisWrongTypeException()
        }
    }

    /**
     * 전달받은 키 목록을 삭제하고, 실제로 존재해서 삭제된 키의 개수를 반환합니다.
     */
    fun del(keys: List<String>): Long =
        keys.count { key ->
            purgeIfExpired(key)
            expires.remove(key)
            store.remove(key) != null
        }.toLong()

    /**
     * 전달받은 키 목록 중 현재 존재하는 키의 개수를 반환합니다.
     */
    fun exists(keys: List<String>): Long =
        keys.count { key ->
            purgeIfExpired(key)
            store.containsKey(key)
        }.toLong()

    /**
     * 지정한 키의 정수 값을 [delta]만큼 증감시키고 결과 값을 반환합니다.
     * 키가 존재하지 않으면 0에서 시작하며, 저장된 값이 정수가 아니면 [NumberFormatException]을 던집니다.
     */
    fun incrBy(key: String, delta: Long): Long {
        purgeIfExpired(key)
        val currentValue = when (val entry = store[key]) {
            null -> 0L
            is RedisValue.StringVal -> entry.value.toLongOrNull()
                ?: throw NumberFormatException("ERR value is not an integer or out of range")
            else -> throw RedisWrongTypeException()
        }

        val updatedValue = Math.addExact(currentValue, delta)
        store[key] = RedisValue.StringVal(updatedValue.toString())
        return updatedValue
    }

    /**
     * Hash 자료구조에 하나 이상의 field-value 쌍을 저장하고, 새로 추가된 필드의 개수를 반환합니다.
     */
    fun hset(key: String, fieldValues: List<Pair<String, String>>): Long {
        purgeIfExpired(key)
        val hash = when (val entry = store[key]) {
            null -> RedisValue.HashVal().also { store[key] = it }
            is RedisValue.HashVal -> entry
            else -> throw RedisWrongTypeException()
        }

        var addedCount = 0L
        for ((field, value) in fieldValues) {
            if (hash.fields.put(field, value) == null) {
                addedCount++
            }
        }
        return addedCount
    }

    /**
     * Hash 자료구조에서 지정한 필드의 값을 조회합니다. 키나 필드가 없으면 null을 반환합니다.
     */
    fun hget(key: String, field: String): String? {
        purgeIfExpired(key)
        return when (val entry = store[key]) {
            null -> null
            is RedisValue.HashVal -> entry.fields[field]
            else -> throw RedisWrongTypeException()
        }
    }

    /**
     * Hash 자료구조의 모든 필드와 값을 [field1, value1, field2, value2, ...] 형태로 반환합니다.
     */
    fun hgetAll(key: String): List<String> {
        purgeIfExpired(key)
        val entry = store[key] ?: return emptyList()
        if (entry !is RedisValue.HashVal) throw RedisWrongTypeException()

        val result = ArrayList<String>(entry.fields.size * 2)
        for ((field, value) in entry.fields) {
            result.add(field)
            result.add(value)
        }
        return result
    }

    /**
     * Hash 자료구조에서 지정한 필드들을 삭제하고 실제로 삭제된 필드 개수를 반환합니다.
     * 모든 필드가 삭제되어 빈 Hash가 되면 키 자체도 함께 삭제합니다.
     */
    fun hdel(key: String, fields: List<String>): Long {
        purgeIfExpired(key)
        val entry = store[key] ?: return 0L
        if (entry !is RedisValue.HashVal) throw RedisWrongTypeException()

        val deletedCount = fields.count { field -> entry.fields.remove(field) != null }.toLong()
        if (entry.fields.isEmpty()) {
            store.remove(key)
            expires.remove(key)
        }
        return deletedCount
    }

    /**
     * List 자료구조의 왼쪽(머리)에 값들을 순서대로 삽입하고 전체 리스트 길이를 반환합니다.
     */
    fun lpush(key: String, values: List<String>): Long {
        purgeIfExpired(key)
        val list = when (val entry = store[key]) {
            null -> RedisValue.ListVal().also { store[key] = it }
            is RedisValue.ListVal -> entry
            else -> throw RedisWrongTypeException()
        }
        for (value in values) {
            list.items.addFirst(value)
        }
        return list.items.size.toLong()
    }

    /**
     * List 자료구조의 오른쪽(꼬리)에 값들을 순서대로 삽입하고 전체 리스트 길이를 반환합니다.
     */
    fun rpush(key: String, values: List<String>): Long {
        purgeIfExpired(key)
        val list = when (val entry = store[key]) {
            null -> RedisValue.ListVal().also { store[key] = it }
            is RedisValue.ListVal -> entry
            else -> throw RedisWrongTypeException()
        }
        for (value in values) {
            list.items.addLast(value)
        }
        return list.items.size.toLong()
    }

    /**
     * List 자료구조의 왼쪽(머리)에서 원소를 하나 꺼내 반환합니다.
     * 리스트가 비게 되면 키 자체도 함께 삭제합니다.
     */
    fun lpop(key: String): String? = popList(key, fromLeft = true)

    /**
     * List 자료구조의 오른쪽(꼬리)에서 원소를 하나 꺼내 반환합니다.
     * 리스트가 비게 되면 키 자체도 함께 삭제합니다.
     */
    fun rpop(key: String): String? = popList(key, fromLeft = false)

    private fun popList(key: String, fromLeft: Boolean): String? {
        purgeIfExpired(key)
        val entry = store[key] ?: return null
        if (entry !is RedisValue.ListVal) throw RedisWrongTypeException()

        val popped = if (fromLeft) entry.items.removeFirstOrNull() else entry.items.removeLastOrNull()
        if (entry.items.isEmpty()) {
            store.remove(key)
            expires.remove(key)
        }
        return popped
    }

    /**
     * List 자료구조의 [start]부터 [stop]까지(양 끝 포함)의 원소들을 반환합니다.
     * 음수 인덱스는 끝에서부터의 위치(-1은 마지막 원소)로 변환합니다.
     */
    fun lrange(key: String, start: Int, stop: Int): List<String> {
        purgeIfExpired(key)
        val entry = store[key] ?: return emptyList()
        if (entry !is RedisValue.ListVal) throw RedisWrongTypeException()

        val size = entry.items.size
        if (size == 0) return emptyList()

        val normalizedStart = (if (start < 0) size + start else start).coerceAtLeast(0)
        val normalizedStop = (if (stop < 0) size + stop else stop).coerceAtMost(size - 1)
        if (normalizedStart > normalizedStop || normalizedStart >= size) {
            return emptyList()
        }

        val result = ArrayList<String>(normalizedStop - normalizedStart + 1)
        for (i in normalizedStart..normalizedStop) {
            result.add(entry.items[i])
        }
        return result
    }

    /**
     * List 자료구조의 길이를 반환합니다. 키가 존재하지 않으면 0을 반환합니다.
     */
    fun llen(key: String): Long {
        purgeIfExpired(key)
        val entry = store[key] ?: return 0L
        if (entry !is RedisValue.ListVal) throw RedisWrongTypeException()
        return entry.items.size.toLong()
    }

    /**
     * Sorted Set에 하나 이상의 (score, member) 쌍을 추가하거나 기존 멤버의 점수를 갱신합니다.
     * 새로 추가된 멤버의 개수를 반환합니다.
     */
    fun zadd(key: String, memberScores: List<Pair<Double, String>>): Long {
        purgeIfExpired(key)
        val zset = when (val entry = store[key]) {
            null -> RedisValue.ZSetVal().also { store[key] = it }
            is RedisValue.ZSetVal -> entry
            else -> throw RedisWrongTypeException()
        }

        var addedCount = 0L
        for ((score, member) in memberScores) {
            val oldScore = zset.scores.put(member, score)
            if (oldScore == null) {
                addedCount++
            } else {
                zset.sorted.remove(ZSetEntry(member, oldScore))
            }
            zset.sorted.add(ZSetEntry(member, score))
        }
        return addedCount
    }

    /**
     * Sorted Set에서 지정한 멤버의 점수를 조회합니다. 키나 멤버가 없으면 null을 반환합니다.
     */
    fun zscore(key: String, member: String): Double? {
        purgeIfExpired(key)
        return when (val entry = store[key]) {
            null -> null
            is RedisValue.ZSetVal -> entry.scores[member]
            else -> throw RedisWrongTypeException()
        }
    }

    /**
     * Sorted Set에서 지정한 멤버의 오름차순 순위(0-based)를 반환합니다.
     */
    fun zrank(key: String, member: String): Long? {
        purgeIfExpired(key)
        val entry = store[key] ?: return null
        if (entry !is RedisValue.ZSetVal) throw RedisWrongTypeException()

        val score = entry.scores[member] ?: return null
        return entry.sorted.headSet(ZSetEntry(member, score), false).size.toLong()
    }

    /**
     * Sorted Set의 [start]부터 [stop]까지(양 끝 포함)의 (member, score) 목록을 반환합니다.
     * [reverse]가 true이면 점수 내림차순으로 정렬된 범위를 반환합니다.
     */
    fun zrange(key: String, start: Int, stop: Int, reverse: Boolean = false): List<Pair<String, Double>> {
        purgeIfExpired(key)
        val entry = store[key] ?: return emptyList()
        if (entry !is RedisValue.ZSetVal) throw RedisWrongTypeException()

        val ordered = if (reverse) entry.sorted.descendingSet().toList() else entry.sorted.toList()
        val size = ordered.size
        if (size == 0) return emptyList()

        val normalizedStart = (if (start < 0) size + start else start).coerceAtLeast(0)
        val normalizedStop = (if (stop < 0) size + stop else stop).coerceAtMost(size - 1)
        if (normalizedStart > normalizedStop || normalizedStart >= size) {
            return emptyList()
        }

        val result = ArrayList<Pair<String, Double>>(normalizedStop - normalizedStart + 1)
        for (i in normalizedStart..normalizedStop) {
            val item = ordered[i]
            result.add(item.member to item.score)
        }
        return result
    }

    /**
     * Sorted Set에서 지정한 멤버들을 삭제하고 실제로 삭제된 개수를 반환합니다.
     * 모든 멤버가 삭제되면 키 자체도 함께 제거합니다.
     */
    fun zrem(key: String, members: List<String>): Long {
        purgeIfExpired(key)
        val entry = store[key] ?: return 0L
        if (entry !is RedisValue.ZSetVal) throw RedisWrongTypeException()

        var removedCount = 0L
        for (member in members) {
            val oldScore = entry.scores.remove(member)
            if (oldScore != null) {
                entry.sorted.remove(ZSetEntry(member, oldScore))
                removedCount++
            }
        }
        if (entry.scores.isEmpty()) {
            store.remove(key)
            expires.remove(key)
        }
        return removedCount
    }

    /**
     * 지정한 키에 초(second) 단위의 만료 시간(TTL)을 설정합니다.
     * 키가 존재하여 설정에 성공하면 true, 키가 없으면 false를 반환합니다.
     */
    fun expire(key: String, ttlSeconds: Long): Boolean =
        pexpire(key, ttlSeconds * 1000L)

    /**
     * 지정한 키에 밀리초(millisecond) 단위의 만료 시간(TTL)을 설정합니다.
     * 키가 존재하여 설정에 성공하면 true, 키가 없으면 false를 반환합니다.
     */
    fun pexpire(key: String, ttlMillis: Long): Boolean {
        purgeIfExpired(key)
        if (!store.containsKey(key)) return false

        if (ttlMillis <= 0L) {
            store.remove(key)
            expires.remove(key)
            return true
        }
        expires[key] = clock() + ttlMillis
        return true
    }

    /**
     * 지정한 키의 남은 만료 시간을 초(second) 단위로 반환합니다.
     * - 키가 존재하지 않으면 -2
     * - 키는 존재하지만 만료 시간이 설정되지 않았으면 -1
     */
    fun ttl(key: String): Long {
        val remainingMillis = pttl(key)
        if (remainingMillis < 0L) return remainingMillis
        return (remainingMillis + 999L) / 1000L
    }

    /**
     * 지정한 키의 남은 만료 시간을 밀리초(millisecond) 단위로 반환합니다.
     * - 키가 존재하지 않으면 -2
     * - 키는 존재하지만 만료 시간이 설정되지 않았으면 -1
     */
    fun pttl(key: String): Long {
        purgeIfExpired(key)
        if (!store.containsKey(key)) return -2L
        val expireAt = expires[key] ?: return -1L
        return (expireAt - clock()).coerceAtLeast(0L)
    }

    /**
     * 지정한 키에 설정된 만료 시간(TTL)을 제거하여 영구 보존 상태로 만듭니다.
     * 만료 시간이 실제로 제거되었으면 true, 키가 없거나 원래 만료 시간이 없었으면 false를 반환합니다.
     */
    fun persist(key: String): Boolean {
        purgeIfExpired(key)
        if (!store.containsKey(key)) return false
        return expires.remove(key) != null
    }

    /**
     * 적극적 만료(Active Expiration):
     * 아무도 조회하지 않는 만료 키가 메모리에 계속 남는 것을 방지하기 위해,
     * 이벤트 루프가 주기적으로(기본 100ms) 만료 설정된 키 중 최대 [sampleSize]개를 샘플링하여 삭제합니다.
     * 실제 Redis 알고리즘과 동일하게 샘플 중 25% 이상이 만료되었다면 즉시 다음 샘플링을 반복합니다.
     */
    fun activeExpireCycle(sampleSize: Int = DEFAULT_EXPIRE_SAMPLE_SIZE): Int {
        if (expires.isEmpty()) return 0

        var totalPurged = 0
        while (expires.isNotEmpty()) {
            val sampledKeys = expires.keys.take(sampleSize)
            if (sampledKeys.isEmpty()) break

            val purgedInBatch = sampledKeys.count { key -> purgeIfExpired(key) }
            totalPurged += purgedInBatch

            // 만료된 키 비율이 25% 이하이면 이번 사이클 종료
            if (purgedInBatch * 4 <= sampledKeys.size) {
                break
            }
        }
        return totalPurged
    }

    /**
     * 소극적 만료(Lazy Expiration):
     * 키에 접근하는 시점에 만료 시각이 지났는지 확인하고, 지났다면 즉시 메모리에서 삭제합니다.
     */
    private fun purgeIfExpired(key: String): Boolean {
        val expireAt = expires[key] ?: return false
        if (clock() >= expireAt) {
            store.remove(key)
            expires.remove(key)
            return true
        }
        return false
    }

    /**
     * 저장소의 모든 데이터를 초기화합니다.
     */
    fun clear() {
        store.clear()
        expires.clear()
    }

    /**
     * 현재 저장된 키의 전체 개수를 반환합니다.
     */
    fun size(): Int = store.size

    companion object {
        private const val DEFAULT_EXPIRE_SAMPLE_SIZE = 20
    }
}

