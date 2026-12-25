package com.hermesvoice

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class AgentProfileTest {

    private val settings = SettingsStore(FakePreferences())
    private val listing = """{"profiles":[
        {"name":"default","display_name":"","is_default":true,"model":"opus"},
        {"name":"work","display_name":" Work Bot ","is_default":false,"model":null},
        {"name":"  ","display_name":"nameless"},
        "not an object",
        {"name":"home"}],"unfinished_deletes":[]}"""

    /**
     * Signs in to a loopback HTTP server that answers every request with [body], and runs [test];
     * returns the head (request line and headers) of each request.
     */
    private fun withServer(body: String, status: String = "200 OK", test: () -> Unit): List<List<String>> {
        val heads = CopyOnWriteArrayList<List<String>>()
        ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        server.accept().use { socket ->
                            val reader = socket.getInputStream().bufferedReader()
                            val head = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                            heads.add(head)
                            val length = head.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                                ?.substringAfter(':')?.trim()?.toInt() ?: 0
                            repeat(length) { reader.read() }
                            val bytes = body.toByteArray()
                            socket.getOutputStream().write(
                                "HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                                    .toByteArray() + bytes,
                            )
                        }
                    }
                }
            }
            val base = "http://127.0.0.1:${server.localPort}"
            settings.changeServer(base)
            settings.saveTokens(
                AuthSnapshot(base, "access", "refresh", "github", System.currentTimeMillis() / 1000 + 3600),
            ) { true }
            test()
        }
        return heads
    }

    @Test
    fun listsTheProfilesOfTheServer() {
        val heads = withServer(listing) {
            val profiles = runBlocking { withTimeout(20_000L) { HermesClient(settings).listProfiles() } }
            assertEquals(
                listOf(
                    AgentProfile("default", "", "opus", isDefault = true),
                    AgentProfile("work", "Work Bot", "", isDefault = false),
                    AgentProfile("home", "", "", isDefault = false),
                ),
                profiles,
            )
            assertEquals(listOf("default", "Work Bot", "home"), profiles.map { it.label })
        }
        assertEquals("GET /api/profiles HTTP/1.1", heads.single().first())
        assertTrue("Authorization: Bearer access" in heads.single())
    }

    @Test
    fun anUnusableListingIsAnError() {
        for (body in listOf("<html>", "", "[]", "{}", """{"profiles":null}""", """{"profiles":{}}""")) {
            assertThrows(body, HermesException::class.java) { parseAgentProfiles(body) }
        }
        withServer("""{"detail":"Not Found"}""", status = "404 Not Found") {
            val failure = runCatching { runBlocking { HermesClient(settings).listProfiles() } }.exceptionOrNull()
            assertTrue(failure is HermesException)
            assertEquals("Not Found", failure?.message)
        }
        assertEquals(emptyList<AgentProfile>(), parseAgentProfiles("""{"profiles":[]}"""))
    }

    @Test
    fun turnsAreRunAndPreparedWithTheChosenAgent() {
        val gateway = FakeGateway { method, req ->
            if (method != "prompt.submit") return@FakeGateway false
            result(req, """{"admission_id":"mine","status":"queued"}""")
            event("message.complete", """{"text":"ok"}""", "mine", 1)
            true
        }
        fun profiles(method: String) =
            gateway.requests.filter { it.getString("method") == method }.map { it.getJSONObject("params").opt("profile") }

        withServer("""{"ticket":"t"}""") {
            val client = HermesClient(settings, gateway)
            runBlocking {
                withTimeout(20_000L) {
                    assertEquals("ok", client.runTurn("hi"))
                    assertEquals(listOf(null), profiles("session.create"))

                    settings.agentProfile = "work"
                    val prepared = client.prepareTurn()
                    assertEquals("work", prepared.profile)
                    assertEquals("ok", client.runTurn("hi", prepared = prepared))
                    assertEquals("the prepared socket was used", 2, gateway.connections)

                    // Switching agents while a turn is prepared.
                    val outdated = client.prepareTurn()
                    settings.agentProfile = "home"
                    assertEquals("ok", client.runTurn("hi", prepared = outdated))
                    assertFalse(outdated.isUsable)
                    assertEquals(4, gateway.connections)
                }
            }
        }
        assertEquals(listOf(null, "work", "home"), profiles("session.create"))
        assertEquals(listOf(null, "work", "home"), profiles("prompt.submit"))
    }

    @Test
    fun thePickerAlwaysOffersTheServerDefaultAndTheStoredChoice() {
        val profiles = parseAgentProfiles(listing)
        assertEquals(
            listOf(
                AgentOption("", "Server default"),
                AgentOption("default", "default", "default · opus"),
                AgentOption("work", "Work Bot", "work"),
                AgentOption("home", "home"),
            ),
            agentOptions("", profiles),
        )
        assertEquals(agentOptions("", profiles), agentOptions("work", profiles))
        assertEquals(listOf("", "gone"), agentOptions("gone", emptyList()).map { it.value })
    }

    @Test
    fun theChosenAgentIsShownByLabelOrStoredName() {
        val profiles = parseAgentProfiles(listing)
        assertEquals("Server default", agentLabel("", profiles))
        assertEquals("Work Bot", agentLabel("work", profiles))
        assertEquals("work", agentLabel("work", emptyList()))
    }
}
