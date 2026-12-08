package net.azisaba.interchatserver

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.cors.routing.*
import net.azisaba.interchatserver.auth.VerificationStore

fun Application.configureSecurity() {
    install(CallLogging)
    install(CORS) {
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Head)
        allowMethod(HttpMethod.Options)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        anyHost()
    }
    TaskScheduler.init()

    authentication {
        bearer("token") {
            realm = "token"
            authenticate { (token) ->
                return@authenticate VerificationStore.authenticate(token)
            }
        }
    }
}
