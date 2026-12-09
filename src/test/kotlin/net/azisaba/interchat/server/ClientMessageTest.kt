package net.azisaba.interchat.server

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import net.azisaba.interchat.server.protocol.OutgoingErrorMessagePacket
import net.azisaba.interchat.server.protocol.OutgoingPacket
import net.azisaba.interchatserver.util.DurationUtil
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse

class ClientMessageTest {
    @Test
    fun translatedMessageKeepsItsKeyAndNestedArgumentsOnTheWire() {
        val message = clientMessage("guild.role_changed", Component.text("Alex"), clientMessage("guild.role.owner"))
        val serializer = GsonComponentSerializer.gson()
        val componentJson = serializer.serialize(message)
        val packet = OutgoingErrorMessagePacket("English fallback", componentJson)
        val decoded = Json.decodeFromString<OutgoingPacket>(Json.encodeToString<OutgoingPacket>(packet))
        val component = assertIs<TranslatableComponent>(serializer.deserialize(assertIs<OutgoingErrorMessagePacket>(decoded).json!!))
        assertEquals("interchat.server.guild.role_changed", component.key())
        assertEquals(message, component)
        assertEquals("Set Alex's role to Owner.", plainFallback(message))
    }

    @Test
    fun plainClientsGetRenderedArgumentsAndTheLegacyErrorShape() {
        val duration = Duration.ofDays(1).plusHours(2).plusMinutes(3).plusSeconds(4)
        val text = plainFallback(clientMessage("hide_all.enabled", DurationUtil.durationComponent(duration)))
        assertEquals("Hide All enabled for 1 d 2 h 3 min 4 s.", text)
        val packet = Json.encodeToString<OutgoingPacket>(OutgoingErrorMessagePacket(text))
        assertFalse("json" in Json.parseToJsonElement(packet).jsonObject)
    }

    private fun plainFallback(component: Component) =
        PlainTextComponentSerializer.plainText().serialize(ClientMessage.renderFallback(component))
}
