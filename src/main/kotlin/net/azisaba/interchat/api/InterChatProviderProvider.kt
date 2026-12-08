package net.azisaba.interchat.api

import org.jetbrains.annotations.ApiStatus

@ApiStatus.Internal
object InterChatProviderProvider {
    fun register(api: InterChat) {
        InterChatProvider::class.java.getDeclaredMethod("register", InterChat::class.java).apply { setAccessible(true) }(null, api)
    }
}
