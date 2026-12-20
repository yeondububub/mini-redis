package com.miniredis.server

import com.miniredis.server.persistence.AofManager
import java.io.File

fun main(args: Array<String>) {
    val enableLogging = "--log" in args
    val server = MiniRedisServer(
        enableCommandLogging = enableLogging,
        aofManager = AofManager(File("appendonly.aof"))
    )

    Runtime.getRuntime().addShutdownHook(
        Thread {
            server.stop()
        }
    )

    server.start()
}

