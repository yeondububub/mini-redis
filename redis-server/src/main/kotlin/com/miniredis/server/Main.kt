package com.miniredis.server

import com.miniredis.server.persistence.AofManager
import java.io.File

fun main() {
    val server = MiniRedisServer(
        aofManager = AofManager(File("appendonly.aof"))
    )

    Runtime.getRuntime().addShutdownHook(
        Thread {
            server.stop()
        }
    )

    server.start()
}

