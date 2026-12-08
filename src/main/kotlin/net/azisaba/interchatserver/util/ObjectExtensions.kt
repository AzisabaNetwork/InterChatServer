package net.azisaba.interchatserver.util

import java.util.UUID

fun String.toUUIDOrNull(): UUID? =
    try {
        UUID.fromString(this)
    } catch (_: IllegalArgumentException) {
        null
    }
