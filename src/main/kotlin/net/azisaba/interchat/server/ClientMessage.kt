package net.azisaba.interchat.server

import kotlinx.serialization.json.Json
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentLike
import net.kyori.adventure.text.renderer.TranslatableComponentRenderer
import net.kyori.adventure.translation.TranslationStore
import java.text.MessageFormat
import java.util.Locale

internal fun clientMessage(key: String, vararg arguments: ComponentLike) =
    Component.translatable("interchat.server.$key", *arguments)

internal object ClientMessage {
    private val renderer = TranslatableComponentRenderer.usingTranslationSource(
        TranslationStore.messageFormat(Key.key("interchat", "server")).apply {
            val messages = checkNotNull(ClientMessage::class.java.getResourceAsStream("/interchat-server-en.json"))
                .bufferedReader(Charsets.UTF_8).use { Json.decodeFromString<Map<String, String>>(it.readText()) }
            registerAll(Locale.ENGLISH, messages.mapValues { (_, value) -> MessageFormat(value, Locale.ENGLISH) })
        }
    )

    fun renderFallback(component: Component): Component = renderer.render(component, Locale.ENGLISH)
}
