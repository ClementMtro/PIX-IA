package com.pixia.litertserver.ktor

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.coroutines.delay
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

const val APP_COOKIE = "pixia_app"

/** Known only to this process: lets the app's own WebView in, but not the phone's other apps. */
val appToken: String = UUID.randomUUID().toString()

/** Opens a route to the app itself, and to anyone giving the admin [password] (any user name). */
fun adminAuth(password: () -> String) = createRouteScopedPlugin("AdminAuth") {
    onCall { call ->
        // Browsers attach credentials by themselves, so other sites must not be able to use them.
        val origin = call.request.header(HttpHeaders.Origin)
        if (origin != null && origin.substringAfter("://") != call.request.header(HttpHeaders.Host)) {
            call.respondText("Cross-site request refused", status = HttpStatusCode.Forbidden)
            return@onCall
        }
        if (same(call.request.cookies[APP_COOKIE], appToken)) return@onCall

        val expected = password()
        if (expected.isEmpty()) {
            call.respondText(
                "Remote access is disabled. Set an admin password in the Pix-IA app on the phone.",
                ContentType.Text.Plain, HttpStatusCode.Forbidden
            )
            return@onCall
        }
        val provided = basicPassword(call.request.header(HttpHeaders.Authorization))
        if (!same(provided, expected)) {
            if (provided != null) delay(1000) // slows down guessing
            call.response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"Pix-IA\", charset=\"UTF-8\"")
            call.respondText("Password required", status = HttpStatusCode.Unauthorized)
        }
    }
}

private fun same(provided: String?, expected: String) =
    provided != null && MessageDigest.isEqual(provided.toByteArray(), expected.toByteArray())

private fun basicPassword(header: String?): String? {
    if (header == null || !header.startsWith("Basic ", ignoreCase = true)) return null
    return try {
        String(Base64.getDecoder().decode(header.substring(6).trim())).substringAfter(":")
    } catch (e: IllegalArgumentException) {
        null
    }
}
