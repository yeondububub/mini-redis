package com.miniredis.server.persistence

import com.miniredis.server.MiniRedisServer
import com.miniredis.server.protocol.RespDecoder
import com.miniredis.server.protocol.RespEncoder
import com.miniredis.server.protocol.RespValue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.Socket
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

class AofManagerTest {

    @Test
    @DisplayName("서버를 종료하고 새 서버 인스턴스로 재시작해도 AOF 파일을 통해 String, Hash, List 데이터가 복구된다")
    fun serverRestoresStateFromAofAfterRestart(@TempDir tempDir: Path) {
        val aofFile = tempDir.resolve("appendonly.aof").toFile()

        val firstServer = MiniRedisServer(port = 0, aofManager = AofManager(aofFile))
        val firstThread = startServerInBackground(firstServer)

        try {
            Socket("127.0.0.1", firstServer.boundPort).use { client ->
                assertEquals(RespValue.OK, sendCommand(client, "SET", "greeting", "안녕 AOF"))
                assertEquals(RespValue.Integer(1L), sendCommand(client, "INCR", "visits"))
                assertEquals(RespValue.Integer(2L), sendCommand(client, "INCR", "visits"))
                assertEquals(RespValue.Integer(2L), sendCommand(client, "HSET", "user:1", "name", "마이", "role", "ADMIN"))
                assertEquals(RespValue.Integer(2L), sendCommand(client, "RPUSH", "queue", "job1", "job2"))
                assertEquals(
                    RespValue.Error("WRONGTYPE Operation against a key holding the wrong kind of value"),
                    sendCommand(client, "GET", "user:1")
                )
            }
        } finally {
            firstServer.stop()
            firstThread.join(1000)
        }

        val restartedServer = MiniRedisServer(port = 0, aofManager = AofManager(aofFile))
        val restartedThread = startServerInBackground(restartedServer)

        try {
            Socket("127.0.0.1", restartedServer.boundPort).use { client ->
                assertEquals(RespValue.BulkString("안녕 AOF"), sendCommand(client, "GET", "greeting"))
                assertEquals(RespValue.BulkString("2"), sendCommand(client, "GET", "visits"))
                assertEquals(RespValue.BulkString("마이"), sendCommand(client, "HGET", "user:1", "name"))
                assertEquals(
                    RespValue.Array(RespValue.BulkString("job1"), RespValue.BulkString("job2")),
                    sendCommand(client, "LRANGE", "queue", "0", "-1")
                )
            }
        } finally {
            restartedServer.stop()
            restartedThread.join(1000)
        }
    }

    private fun startServerInBackground(server: MiniRedisServer): Thread {
        val worker = thread(start = true, isDaemon = true) {
            server.start()
        }
        while (!server.isRunning) {
            Thread.sleep(10)
        }
        return worker
    }

    private fun sendCommand(client: Socket, vararg parts: String): RespValue? {
        val output = client.getOutputStream()
        val input = client.getInputStream()
        val req = RespValue.Array(parts.map { RespValue.BulkString(it) })
        output.write(RespEncoder.encodeToBytes(req))
        output.flush()
        return RespDecoder.decode(input)
    }
}
