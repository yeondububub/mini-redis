package com.miniredis.server.benchmark

import com.miniredis.server.MiniRedisServer
import com.miniredis.server.protocol.RespDecoder
import com.miniredis.server.protocol.RespEncoder
import com.miniredis.server.protocol.RespValue
import java.net.Socket
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.math.ceil

data class BenchmarkConfig(
    val host: String = "127.0.0.1",
    val port: Int = MiniRedisServer.DEFAULT_PORT,
    val clients: Int = 10,
    val totalRequests: Int = 20_000,
    val warmupRequests: Int = 2_000,
    val embedded: Boolean = true
)

data class BenchmarkResult(
    val scenario: String,
    val totalRequests: Int,
    val elapsedMillis: Double,
    val throughputOpsPerSec: Double,
    val avgLatencyMs: Double,
    val p50LatencyMs: Double,
    val p95LatencyMs: Double,
    val p99LatencyMs: Double
)

/**
 * Mini Redis 및 공식 Redis 서버의 초당 처리량(TPS)과 지연 시간(p50/p95/p99)을
 * 동일한 조건으로 측정하기 위한 멀티 클라이언트 부하 테스트 도구.
 */
class MiniRedisBenchmark(
    private val config: BenchmarkConfig
) {

    fun runAll(): List<BenchmarkResult> {
        var embeddedServer: MiniRedisServer? = null
        var serverThread: Thread? = null

        val targetPort = if (config.embedded) {
            val server = MiniRedisServer(port = 0)
            embeddedServer = server
            serverThread = thread(start = true, isDaemon = true, name = "mini-redis-benchmark-server") {
                server.start()
            }
            while (!server.isRunning) {
                Thread.sleep(10)
            }
            server.boundPort
        } else {
            config.port
        }

        try {
            println("=========================================================================")
            println(" Mini Redis Benchmark")
            println(" target  : ${if (config.embedded) "Embedded MiniRedisServer" else "${config.host}:$targetPort"}")
            println(" clients : ${config.clients}, requests: ${config.totalRequests}, warmup: ${config.warmupRequests}")
            println("=========================================================================")

            // 1. JVM JIT 워밍업
            runScenario(
                scenarioName = "WARMUP",
                host = config.host,
                port = targetPort,
                requests = config.warmupRequests
            ) { idx -> commandBytes("SET", "bench:warmup:${idx % 100}", "warmup-value") }

            // 2. 본 측정 시나리오
            val results = listOf(
                runScenario("PING", config.host, targetPort, config.totalRequests) {
                    commandBytes("PING")
                },
                runScenario("SET", config.host, targetPort, config.totalRequests) { idx ->
                    commandBytes("SET", "bench:key:${idx % 1000}", "value-$idx")
                },
                runScenario("GET", config.host, targetPort, config.totalRequests) { idx ->
                    commandBytes("GET", "bench:key:${idx % 1000}")
                },
                runScenario("INCR", config.host, targetPort, config.totalRequests) {
                    commandBytes("INCR", "bench:counter")
                },
                runScenario("HSET", config.host, targetPort, config.totalRequests) { idx ->
                    commandBytes("HSET", "bench:hash:${idx % 100}", "field:${idx % 20}", "val-$idx")
                },
                runScenario("ZADD", config.host, targetPort, config.totalRequests) { idx ->
                    commandBytes("ZADD", "bench:zset", (idx % 1000).toString(), "member:${idx % 500}")
                }
            )

            printReport(results)
            return results
        } finally {
            embeddedServer?.stop()
            serverThread?.join(1000)
        }
    }

    private fun runScenario(
        scenarioName: String,
        host: String,
        port: Int,
        requests: Int,
        payloadBuilder: (Int) -> ByteArray
    ): BenchmarkResult {
        val clientCount = config.clients.coerceAtLeast(1)
        val basePerClient = requests / clientCount
        val remainder = requests % clientCount

        val startGate = CountDownLatch(1)
        val doneLatch = CountDownLatch(clientCount)
        val perClientLatencies = Array(clientCount) { LongArray(0) }

        val workers = (0 until clientCount).map { clientIdx ->
            val myCount = basePerClient + if (clientIdx < remainder) 1 else 0
            val latencies = LongArray(myCount)
            perClientLatencies[clientIdx] = latencies

            thread(start = true, name = "bench-client-$clientIdx") {
                Socket(host, port).use { socket ->
                    socket.tcpNoDelay = true
                    val input = socket.getInputStream().buffered()
                    val output = socket.getOutputStream().buffered()

                    startGate.await()

                    for (i in 0 until myCount) {
                        val globalIdx = clientIdx * basePerClient + i
                        val payload = payloadBuilder(globalIdx)
                        val t0 = System.nanoTime()
                        output.write(payload)
                        output.flush()
                        val response = RespDecoder.decode(input)
                        val t1 = System.nanoTime()

                        check(response != null && response !is RespValue.Error) {
                            "시나리오 $scenarioName 실행 중 에러 응답 수신: $response"
                        }
                        latencies[i] = t1 - t0
                    }
                }
                doneLatch.countDown()
            }
        }

        val startNanos = System.nanoTime()
        startGate.countDown()
        doneLatch.await()
        val endNanos = System.nanoTime()
        workers.forEach { it.join() }

        val allLatencies = LongArray(requests)
        var offset = 0
        for (arr in perClientLatencies) {
            System.arraycopy(arr, 0, allLatencies, offset, arr.size)
            offset += arr.size
        }
        allLatencies.sort()

        val elapsedMillis = (endNanos - startNanos) / 1_000_000.0
        val throughput = requests / (elapsedMillis / 1000.0)
        val avgMs = allLatencies.average() / 1_000_000.0

        return BenchmarkResult(
            scenario = scenarioName,
            totalRequests = requests,
            elapsedMillis = elapsedMillis,
            throughputOpsPerSec = throughput,
            avgLatencyMs = avgMs,
            p50LatencyMs = percentileMs(allLatencies, 0.50),
            p95LatencyMs = percentileMs(allLatencies, 0.95),
            p99LatencyMs = percentileMs(allLatencies, 0.99)
        )
    }

    private fun percentileMs(sortedNanos: LongArray, percentile: Double): Double {
        if (sortedNanos.isEmpty()) return 0.0
        val index = (ceil(sortedNanos.size * percentile).toInt() - 1).coerceIn(0, sortedNanos.lastIndex)
        return sortedNanos[index] / 1_000_000.0
    }

    private fun commandBytes(vararg parts: String): ByteArray =
        RespEncoder.encodeToBytes(RespValue.Array(parts.map { RespValue.BulkString(it) }))

    private fun printReport(results: List<BenchmarkResult>) {
        println()
        println("| Scenario | Requests | Elapsed (ms) | Throughput (ops/sec) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) |")
        println("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
        for (r in results) {
            println(
                String.format(
                    "| %-8s | %8d | %12.1f | %,20.0f | %8.3f | %8.3f | %8.3f | %8.3f |",
                    r.scenario,
                    r.totalRequests,
                    r.elapsedMillis,
                    r.throughputOpsPerSec,
                    r.avgLatencyMs,
                    r.p50LatencyMs,
                    r.p95LatencyMs,
                    r.p99LatencyMs
                )
            )
        }
        println()
    }
}

fun main(args: Array<String>) {
    var host = "127.0.0.1"
    var port = MiniRedisServer.DEFAULT_PORT
    var clients = 10
    var requests = 20_000
    var warmup = 2_000
    var embedded = true

    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--host" -> {
                host = args[++i]
                embedded = false
            }
            "--port" -> {
                port = args[++i].toInt()
                embedded = false
            }
            "--clients" -> clients = args[++i].toInt()
            "--requests" -> requests = args[++i].toInt()
            "--warmup" -> warmup = args[++i].toInt()
            "--embedded" -> embedded = true
        }
        i++
    }

    val benchmark = MiniRedisBenchmark(
        BenchmarkConfig(
            host = host,
            port = port,
            clients = clients,
            totalRequests = requests,
            warmupRequests = warmup,
            embedded = embedded
        )
    )
    benchmark.runAll()
}
