package net.azisaba.interchat.server

import net.azisaba.interchat.api.network.JedisBox

object JedisBoxProvider {
    lateinit var jedisBox: JedisBox

    // initialized in DatabaseInitKt
}
