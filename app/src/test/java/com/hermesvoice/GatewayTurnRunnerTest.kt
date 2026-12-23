package com.hermesvoice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GatewayTurnRunnerTest {

    private val request = Request.Builder().url("http://localhost/api/ws").build()
    private val deltas = mutableListOf<String>()
    private val sessions = FakeSessions("s1")

    private suspend fun run(gateway: FakeGateway, timeouts: GatewayTimeouts = GatewayTimeouts()): String =
        withTimeout(20_000L) {
            GatewayTurnRunner(gateway, sessions, timeouts).run(request, "hi", { deltas.add(it) }, {})
        }

    private fun failure(gateway: FakeGateway, timeouts: GatewayTimeouts = GatewayTimeouts()): String? {
        try {
            runBlocking { run(gateway, timeouts) }
        } catch (e: HermesException) {
            return e.message
        }
        fail("expected a HermesException")
        return null
    }

    private val queued = """{"admission_id":"mine","status":"queued","execution_generation":null}"""

    @Test
    fun eventsOfOtherTurnsAreIgnored() {
        val gateway = FakeGateway { method, req ->
            if (method == "client.capabilities") {
                event("message.complete", """{"text":"before submit"}""")
            }
            if (method != "prompt.submit") return@FakeGateway false
            result(req, queued)
            event("message.delta", """{"text":"old"}""", "other", 1)
            event("message.complete", """{"text":"old answer","admission_id":"other"}""", "other", 1)
            event("message.complete", """{"text":"","admission_id":"other","outcome":"cancelled"}""")
            event("message.complete", """{"text":"elsewhere"}""", "mine", 2, session = "s2")
            event("message.delta", """{"text":"new "}""", "mine", 2)
            event("message.delta", """{"text":null}""", "mine", 2)
            event("message.delta", """{"text":" text"}""", "mine", 2)
            event("message.complete", """{"text":null,"outcome":"completed","status":"complete"}""", "mine", 2)
            true
        }
        assertEquals("new  text", runBlocking { run(gateway) })
        assertEquals(listOf("new ", "new  text"), deltas)
        assertTrue(gateway.closed)
        assertFalse(gateway.cancelled)
        assertFalse("session.interrupt" in gateway.methods)
    }

    @Test
    fun eventsBeforeTheSubmitResponseAreHeldAndFiltered() {
        val gateway = FakeGateway { method, req ->
            if (method != "prompt.submit") return@FakeGateway false
            event("message.complete", """{"text":"old answer"}""", "other", 1)
            event("message.delta", """{"text":"new"}""", "mine", 2)
            event("message.complete", """{"text":"new answer"}""", "mine", 2)
            result(req, queued)
            true
        }
        assertEquals("new answer", runBlocking { run(gateway) })
        assertEquals(listOf("new"), deltas)
    }

    @Test
    fun serverWithoutAdmissionIdsStillWorks() {
        val gateway = FakeGateway { method, req ->
            if (method != "prompt.submit") return@FakeGateway false
            result(req, """{"status":"streaming"}""")
            event("message.complete", """{"text":"answer"}""")
            true
        }
        assertEquals("answer", runBlocking { run(gateway) })
    }

    @Test
    fun failedCompletionAndRunFailedAreErrors() {
        fun gateway(type: String, payload: String) = FakeGateway { method, req ->
            if (method != "prompt.submit") return@FakeGateway false
            result(req, queued)
            event(type, payload, "mine", 2)
            true
        }
        val lost = gateway("message.complete", """{"text":"Worker execution is unknown.","outcome":"unknown","status":"error"}""")
        assertEquals("Worker execution is unknown.", failure(lost))
        assertTrue(lost.cancelled)
        assertFalse("already ended", "session.interrupt" in lost.methods)
        assertEquals("Rate limited", failure(gateway("run.failed", """{"error":null,"message":"Rate limited"}""")))
        assertEquals("Run cancelled", failure(gateway("run.cancelled", "{}")))
    }

    /** Starts a turn, cancels it once [submitted] completes, and returns after it has fully ended. */
    private fun cancelWhen(submitted: CompletableDeferred<Unit>, gateway: FakeGateway) = runBlocking {
        val turn = async(Dispatchers.Default) { run(gateway) }
        withTimeout(10_000L) { submitted.await() }
        turn.cancelAndJoin()
    }

    @Test
    fun cancelInterruptsTheRunningGeneration() {
        val submitted = CompletableDeferred<Unit>()
        val gateway = FakeGateway { method, req ->
            when (method) {
                "prompt.submit" -> {
                    result(req, queued)
                    event("message.start", "{}", "other", 6)
                    event("message.start", "{}", "mine", 7)
                    submitted.complete(Unit)
                }
                "session.interrupt" -> {
                    event("message.delta", """{"text":"late"}""", "mine", 7)
                    result(req, "{}")
                }
                else -> return@FakeGateway false
            }
            true
        }
        cancelWhen(submitted, gateway)
        val params = gateway.paramsOf("session.interrupt")
        assertEquals("s1", params.getString("session_id"))
        assertEquals(7, params.getInt("execution_generation"))
        assertEquals("cancelled turns stream nothing", emptyList<String>(), deltas)
        assertTrue(gateway.cancelled)
    }

    @Test
    fun cancelWithdrawsAQueuedPromptWithoutTouchingTheRunningTurn() {
        val submitted = CompletableDeferred<Unit>()
        val gateway = FakeGateway { method, req ->
            when (method) {
                "prompt.submit" -> {
                    result(req, queued)
                    event("message.delta", """{"text":"theirs"}""", "other", 6)
                    submitted.complete(Unit)
                }
                "prompt.cancel" -> result(req, "{}")
                else -> return@FakeGateway false
            }
            true
        }
        cancelWhen(submitted, gateway)
        assertEquals("mine", gateway.paramsOf("prompt.cancel").getString("admission_id"))
        assertFalse("session.interrupt" in gateway.methods)
    }

    @Test
    fun cancelBeforeTheSubmitResponseWaitsForItThenInterrupts() {
        val submitted = CompletableDeferred<Unit>()
        val gateway = FakeGateway { method, req ->
            when (method) {
                "prompt.submit" -> {
                    submitted.complete(Unit)
                    Thread {
                        Thread.sleep(200)
                        result(req, """{"admission_id":"mine","status":"started","execution_generation":3}""")
                    }.start()
                }
                "session.interrupt" -> result(req, "{}")
                else -> return@FakeGateway false
            }
            true
        }
        cancelWhen(submitted, gateway)
        assertEquals(3, gateway.paramsOf("session.interrupt").getInt("execution_generation"))
    }

    @Test
    fun turnTimeoutInterruptsAndDropsTheSocket() {
        val gateway = FakeGateway { method, req ->
            if (method != "prompt.submit") return@FakeGateway false
            result(req, """{"admission_id":"mine","status":"started","execution_generation":4}""")
            true
        }
        // The gateway never answers the interrupt either; stopping stays bounded.
        assertEquals("Hermes took too long to answer", failure(gateway, GatewayTimeouts(turnMs = 100L, stopMs = 100L)))
        assertEquals(4, gateway.paramsOf("session.interrupt").getInt("execution_generation"))
        assertTrue(gateway.cancelled)
    }

    @Test
    fun rejectedPromptIsNotInterrupted() {
        val gateway = FakeGateway { method, req ->
            if (method != "prompt.submit") return@FakeGateway false
            error(req, "queue_full")
            true
        }
        assertEquals("queue_full", failure(gateway))
        assertEquals("prompt.submit", gateway.methods.last())
    }

    @Test
    fun connectionLossOrTimeoutDuringResumeKeepsTheSession() {
        val dropped = FakeGateway { method, _ -> (method == "session.resume").also { if (it) drop() } }
        assertEquals("WebSocket error: connection reset", failure(dropped))
        assertEquals("s1", sessions.sessionId)

        val silent = FakeGateway { method, _ -> method == "session.resume" }
        assertEquals("Timed out waiting for session.resume", failure(silent, GatewayTimeouts(rpcMs = 100L)))
        assertEquals("s1", sessions.sessionId)
        assertFalse("session.create" in dropped.methods + silent.methods)
    }

    @Test
    fun rejectedOrMismatchedResumeStartsANewSession() {
        val answers = listOf<FakeGateway.(org.json.JSONObject) -> Unit>(
            { error(it, "not_found") },
            { result(it, """{"session_id":null}""") },
        )
        for (answer in answers) {
            sessions.sessionId = "stale"
            val gateway = FakeGateway { method, req ->
                when (method) {
                    "session.resume" -> answer(req)
                    "session.create" -> {
                        assertEquals("cleared before creating", "", sessions.sessionId)
                        result(req, """{"session_id":"s1"}""")
                    }
                    "prompt.submit" -> {
                        result(req, queued)
                        event("message.complete", """{"text":"ok"}""", "mine", 1)
                    }
                    else -> return@FakeGateway false
                }
                true
            }
            assertEquals("ok", runBlocking { run(gateway) })
            assertEquals("s1", sessions.sessionId)
        }
    }

    @Test
    fun nullSessionIdFromCreateIsAnErrorNotTheWordNull() {
        sessions.sessionId = ""
        val gateway = FakeGateway { method, req ->
            (method == "session.create").also { if (it) result(req, """{"session_id":null}""") }
        }
        assertEquals("Gateway returned no session_id", failure(gateway))
        assertEquals("", sessions.sessionId)
    }
}
