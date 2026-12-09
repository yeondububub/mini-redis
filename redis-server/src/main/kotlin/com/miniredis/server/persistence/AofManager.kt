package com.miniredis.server.persistence

import com.miniredis.server.command.CommandDispatcher
import com.miniredis.server.protocol.RespDecoder
import com.miniredis.server.protocol.RespEncoder
import com.miniredis.server.protocol.RespValue
import java.io.File
import java.io.FileOutputStream

/**
 * AOF(Append Only File) 영속성 관리자.
 * 데이터를 변경하는 명령어가 성공할 때마다 RESP 원문 그대로 파일 끝에 기록하고,
 * 서버 시작 시 파일의 명령어들을 순서대로 재생(Replay)하여 메모리 상태를 복구합니다.
 */
class AofManager(
    private val aofFile: File
) {
    private var outputStream: FileOutputStream? = null

    fun isWriteCommand(request: RespValue): Boolean {
        if (request !is RespValue.Array || request.elements.isEmpty()) return false
        val command = request.elements[0].asString()?.uppercase() ?: return false
        return command in WRITE_COMMANDS
    }

    fun append(request: RespValue) {
        val stream = ensureOutputStream()
        stream.write(RespEncoder.encodeToBytes(request))
        stream.flush()
    }

    fun load(dispatcher: CommandDispatcher): Int {
        if (!aofFile.exists() || aofFile.length() == 0L) return 0

        var replayedCount = 0
        aofFile.inputStream().buffered().use { input ->
            while (true) {
                val request = RespDecoder.decode(input) ?: break
                dispatcher.dispatch(request)
                replayedCount++
            }
        }
        return replayedCount
    }

    fun close() {
        runCatching { outputStream?.close() }
        outputStream = null
    }

    private fun ensureOutputStream(): FileOutputStream {
        outputStream?.let { return it }
        aofFile.parentFile?.mkdirs()
        return FileOutputStream(aofFile, true).also { outputStream = it }
    }

    companion object {
        private val WRITE_COMMANDS = setOf(
            "SET", "SETNX", "SETEX", "PSETEX", "DEL",
            "INCR", "DECR", "INCRBY", "DECRBY",
            "EXPIRE", "PEXPIRE", "PERSIST",
            "HSET", "HDEL",
            "LPUSH", "RPUSH", "LPOP", "RPOP",
            "ZADD", "ZREM",
            "FLUSHDB", "FLUSHALL"
        )
    }
}
