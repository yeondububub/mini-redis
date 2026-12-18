package com.miniredis.server.benchmark

import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MiniRedisBenchmarkTest {

    @Test
    @DisplayName("MiniRedisBenchmark가 6개 시나리오를 실행하고 TPS와 정렬된 p50/p95/p99 레이턴시를 계산한다")
    fun benchmarkProducesValidMetrics() {
        val benchmark = MiniRedisBenchmark(
            BenchmarkConfig(
                clients = 2,
                totalRequests = 200,
                warmupRequests = 20,
                embedded = true
            )
        )

        val results = benchmark.runAll()

        assertEquals(listOf("PING", "SET", "GET", "INCR", "HSET", "ZADD"), results.map { it.scenario })
        for (result in results) {
            assertEquals(200, result.totalRequests)
            assertTrue(result.throughputOpsPerSec > 0.0, "${result.scenario} TPS는 0보다 커야 합니다.")
            assertTrue(result.p50LatencyMs <= result.p95LatencyMs, "${result.scenario} p50 <= p95 이어야 합니다.")
            assertTrue(result.p95LatencyMs <= result.p99LatencyMs, "${result.scenario} p95 <= p99 이어야 합니다.")
        }
    }
}
