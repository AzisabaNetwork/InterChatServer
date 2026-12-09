package net.azisaba.interchatserver.util

import net.azisaba.interchat.server.clientMessage
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import java.time.Duration
import java.util.*

object DurationUtil {
    @Throws(IllegalArgumentException::class)
    fun convertStringToDuration(durationString: String): Duration {
        var str = durationString
        str = str.lowercase()
        var duration = Duration.ofSeconds(0)
        while (str.isNotEmpty()) {
            val indexes = mutableListOf(str.indexOf("d"), str.indexOf("h"), str.indexOf("m"), str.indexOf("s"))
            indexes.removeIf { it < 0 }
            val minIndex = indexes.toIntArray().min()
            val numStr = str.substring(0, minIndex)
            require(numStr.isNotEmpty())
            val amount = try {
                numStr.toInt()
            } catch (ex: NumberFormatException) {
                throw IllegalArgumentException()
            }
            require(amount >= 0)
            val unit = str[minIndex]
            when (unit) {
                'd' -> duration = duration.plusDays(amount.toLong())
                'h' -> duration = duration.plusHours(amount.toLong())
                'm' -> duration = duration.plusMinutes(amount.toLong())
                's' -> duration = duration.plusSeconds(amount.toLong())
            }
            str = str.substring(minIndex + 1)
        }
        return duration
    }

    fun durationComponent(duration: Duration): Component {
        val units = listOf(
            "days" to duration.toDaysPart(),
            "hours" to duration.toHoursPart().toLong(),
            "minutes" to duration.toMinutesPart().toLong(),
            "seconds" to duration.toSecondsPart().toLong(),
        )
        val parts = units.filter { (_, value) -> value > 0 }
            .map { (unit, value) -> clientMessage("duration.$unit", Component.text(value)) }
        return Component.join(JoinConfiguration.separator(Component.space()), parts)
    }
}
