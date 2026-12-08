package net.azisaba.interchatserver

import java.nio.file.Files
import java.time.Instant
import java.util.*
import kotlin.concurrent.schedule

object TaskScheduler : Timer("Async Task Scheduler", true) {
    fun init() {
        schedule(1000 * 60 * 60, 1000 * 60 * 60) {
            try {
                val instant = Instant.now().minusSeconds(60 * 60)
                Files.list(WorkingDirectory.images).forEach { path ->
                    if (Files.getLastModifiedTime(path).toInstant() < instant) {
                        Files.delete(path)
                    }
                }
            } catch (e: Exception) {
                Logger.currentLogger.warn("Error cleaning images", e)
            }
        }
    }
}
