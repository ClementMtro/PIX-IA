package com.pixia.litertserver

import com.pixia.litertserver.ktor.APP_COOKIE
import com.pixia.litertserver.ktor.adminAuth
import com.pixia.litertserver.ktor.appToken
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.basicAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Test

class AdminAuthTest {
    /** Status of a request, checking that the handler only runs when access is granted. */
    private fun status(password: String, request: HttpRequestBuilder.() -> Unit): HttpStatusCode {
        var status = HttpStatusCode.OK
        testApplication {
            var handled = false
            routing {
                route("/admin") {
                    install(adminAuth { password })
                    post("/delete") {
                        handled = true
                        call.respondText("ok")
                    }
                }
            }
            status = client.post("/admin/delete", request).status
            assertEquals(status == HttpStatusCode.OK, handled)
        }
        return status
    }

    @Test
    fun onlyTheAppGetsInWithoutPassword() {
        assertEquals(HttpStatusCode.Forbidden, status("") {})
        assertEquals(HttpStatusCode.Forbidden, status("") { basicAuth("admin", "") })
        assertEquals(HttpStatusCode.Forbidden, status("") { header("Cookie", "$APP_COOKIE=guess") })
        assertEquals(HttpStatusCode.OK, status("") { header("Cookie", "$APP_COOKIE=$appToken") })
    }

    @Test
    fun checksPassword() {
        assertEquals(HttpStatusCode.Unauthorized, status("secret") {})
        assertEquals(HttpStatusCode.Unauthorized, status("secret") { basicAuth("admin", "wrong") })
        assertEquals(HttpStatusCode.OK, status("secret") { basicAuth("admin", "secret") })
    }

    @Test
    fun refusesOtherSites() {
        assertEquals(HttpStatusCode.Forbidden, status("secret") {
            basicAuth("admin", "secret")
            header("Origin", "http://evil.example")
        })
        assertEquals(HttpStatusCode.OK, status("secret") {
            basicAuth("admin", "secret")
            header("Host", "phone:3000")
            header("Origin", "http://phone:3000")
        })
    }
}
