package com.hermesvoice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GatewayTurnRunnerTest {

    private val request = Request.Builder().url("http://localhost/api/ws").build()
    private val deltas = mutableListOf<String>()
    private val sessions = FakeSessions("s1")

    private suspend fun run(gateway: FakeGateway, timeouts: GatewayTimeouts = GatewayTimeouts()): String =
        withTimeout(20_000L) {
            GatewayTurnRunner(gateway, sessions, timeouts).run(request, "hi", { deltas.add(it) }, {})
        }

    private fun failure(gateway: FakeGateway, timeouts: GatewayTimeouts = GatewayTimeouts()): String? =
        exception(gateway, timeouts).message

    private fun exception(
        gateway: FakeGateway,
        timeouts: GatewayTimeouts = GatewayTimeouts(),
        voiceTurn: Boolean = false,
    ): HermesException {
        try {
            runBlocking {
                withTimeout(20_000L) {
                    GatewayTurnRunner(gateway, sessions, timeouts).run(request, "hi", {}, {}, voiceTurn)
                }
            }
        } catch (e: HermesException) {
            return e
        }
        throw AssertionError("expected a HermesException")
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
        // How many steps are shown depends on timing; the last one is always the whole text.
        assertEquals("new  text", deltas.last())
        assertTrue(deltas.toString(), deltas.all { "new  text".startsWith(it) })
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
    fun serverErrorDuringResumeFailsTheTurnAndKeepsTheSession() {
        // As sent by <hermes-install>: gateway/session_controls.py, tui_gateway/methods_session.py.
        val refusals = listOf<Triple<Int, String, String?>>(
            Triple(5001, "storage_unavailable", "storage_unavailable"),
            Triple(4001, "runtime_draining", "runtime_draining"),
            Triple(4001, "runtime_retired", "runtime_retired"),
            Triple(4001, "permission_denied", "permission_denied"),
            Triple(5000, "state.db unavailable", null),
            Triple(4130, "session too large to resume", null),
            Triple(4007, "session no longer live; retry resume", null),
        )
        for ((code, message, reason) in refusals) {
            val gateway = FakeGateway { method, req ->
                (method == "session.resume").also { if (it) error(req, message, code, reason) }
            }
            assertEquals(message, failure(gateway))
            assertEquals(message, "s1", sessions.sessionId)
            assertFalse("session.create" in gateway.methods)
            assertFalse("prompt.submit" in gateway.methods)
        }
    }

    @Test
    fun redirectedResumeAdoptsTheNewSessionId() {
        sessions.sessionId = "old"
        val gateway = FakeGateway { method, req ->
            when (method) {
                "session.resume" -> result(req, """{"session_id":"tip"}""")
                "prompt.submit" -> {
                    result(req, queued)
                    event("message.complete", """{"text":"ok"}""", "mine", 1, session = "tip")
                }
                else -> return@FakeGateway false
            }
            true
        }
        assertEquals("ok", runBlocking { run(gateway) })
        assertEquals("tip", sessions.sessionId)
        assertEquals("tip", gateway.paramsOf("prompt.submit").getString("session_id"))
        assertFalse("session.create" in gateway.methods)
    }

    @Test
    fun ownTimeoutsAreErrorsButTheCallersTimeoutStaysACancellation() {
        val stages = mapOf(
            "ready" to { FakeGateway(ready = false) { _, _ -> false } },
            "session.resume" to { FakeGateway { method, _ -> method == "session.resume" } },
            "prompt.submit" to { FakeGateway { method, _ -> method == "prompt.submit" } },
            "reply" to {
                FakeGateway { method, req -> (method == "prompt.submit").also { if (it) result(req, queued) } }
            },
        )
        for ((stage, gateway) in stages) {
            val dropped = gateway()
            try {
                runBlocking {
                    withTimeout(100L) {
                        GatewayTurnRunner(dropped, sessions, GatewayTimeouts(stopMs = 50L)).run(request, "hi", {}, {})
                    }
                }
                fail("expected a timeout at $stage")
            } catch (e: TimeoutCancellationException) {
                assertTrue(stage, dropped.cancelled)
            }
        }
        assertEquals(
            "Gateway did not become ready in time",
            failure(stages.getValue("ready")(), GatewayTimeouts(readyMs = 50L)),
        )
        assertEquals(
            "Timed out waiting for prompt.submit",
            failure(stages.getValue("prompt.submit")(), GatewayTimeouts(rpcMs = 50L, stopMs = 50L)),
        )
    }

    @Test
    fun unknownSessionOrMissingIdStartsANewSession() {
        val answers = listOf<FakeGateway.(org.json.JSONObject) -> Unit>(
            { error(it, "not_found", 4001, "not_found") },
            { error(it, "not_found") },
            { error(it, "session not found", 4007) },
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

    private fun FakeGateway.paramsOfAll(method: String) =
        requests.filter { it.getString("method") == method }.map { it.getJSONObject("params") }

    private fun FakeGateway.answer(req: org.json.JSONObject, text: String = "ok") {
        result(req, queued)
        event("message.complete", """{"text":"$text"}""", "mine", 1)
    }

    private fun answering() = FakeGateway { method, req ->
        (method == "prompt.submit").also { if (it) answer(req) }
    }

    private fun GatewayTurnRunner.turn(voiceTurn: Boolean, onConnected: () -> Unit = {}): String = runBlocking {
        withTimeout(20_000L) { run(request, "hi", { deltas.add(it) }, {}, voiceTurn, onConnected) }
    }

    @Test
    fun onlySpokenTurnsAreMarkedAsVoiceTurns() {
        val gateway = answering()
        val runner = GatewayTurnRunner(gateway, sessions)
        assertEquals("ok", runner.turn(voiceTurn = true))
        assertEquals("ok", runner.turn(voiceTurn = false))
        val (spoken, typed) = gateway.paramsOfAll("prompt.submit")
        assertEquals(true, spoken.get("voice_turn"))
        assertFalse(typed.has("voice_turn"))
    }

    @Test
    fun aGatewayWithoutVoiceTurnGetsThePromptAgainWithoutIt() {
        val gateway = FakeGateway { method, req ->
            if (method != "prompt.submit") return@FakeGateway false
            if (req.getJSONObject("params").has("voice_turn")) {
                // Another viewer's turn on a server without admission ids: must not become our reply.
                event("message.delta", """{"text":"stale"}""")
                event("message.complete", """{"text":"stale"}""")
                error(req, "invalid_params")
            } else {
                event("message.delta", """{"text":"new"}""", "mine", 1)
                result(req, queued)
                event("message.complete", """{"text":""}""", "mine", 1)
            }
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)
        var connected = 0
        assertEquals("new", runner.turn(voiceTurn = true) { connected++ })
        assertEquals(1, connected)
        assertEquals(listOf("new"), deltas)
        assertFalse("session.interrupt" in gateway.methods)

        assertEquals("new", runner.turn(voiceTurn = true))
        val submits = gateway.paramsOfAll("prompt.submit")
        assertEquals(listOf(true, false, false), submits.map { it.has("voice_turn") })
        assertEquals("fresh submission ids", 3, submits.map { it.getString("submission_id") }.toSet().size)
    }

    @Test
    fun otherRefusalsOfAVoiceTurnAreNotRetried() {
        val gateway = FakeGateway { method, req ->
            (method == "prompt.submit").also { if (it) error(req, "queue_full", 4001, "queue_full") }
        }
        try {
            GatewayTurnRunner(gateway, sessions).turn(voiceTurn = true)
            fail("expected a HermesException")
        } catch (e: HermesException) {
            assertEquals("queue_full", e.message)
        }
        assertEquals(1, gateway.paramsOfAll("prompt.submit").size)
    }

    @Test
    fun aRepeatedInvalidParamsRefusalFailsTheTurn() {
        val gateway = FakeGateway { method, req ->
            (method == "prompt.submit").also { if (it) error(req, "invalid_params", 4001, "invalid_params") }
        }
        try {
            GatewayTurnRunner(gateway, sessions).turn(voiceTurn = true)
            fail("expected a HermesException")
        } catch (e: HermesException) {
            assertEquals("invalid_params", e.message)
        }
        assertEquals(2, gateway.paramsOfAll("prompt.submit").size)
    }

    @Test
    fun onConnectedIsCalledOnceBetweenTheSessionAndThePrompt() {
        for (saved in listOf("s1", "")) {
            sessions.sessionId = saved
            val gateway = answering()
            val seen = mutableListOf<String>()
            GatewayTurnRunner(gateway, sessions).turn(voiceTurn = false) { seen.add(gateway.methods.last()) }
            assertEquals(listOf(if (saved.isEmpty()) "session.create" else "session.resume"), seen)
        }
    }

    @Test
    fun resumeAsksToOmitTheTranscript() {
        val gateway = answering()
        assertEquals("ok", runBlocking { run(gateway) })
        val params = gateway.paramsOf("session.resume")
        assertEquals("s1", params.getString("session_id"))
        assertEquals(true, params.get("omit_messages"))
    }

    @Test
    fun aGatewayWithoutOmitMessagesIsResumedWithoutIt() {
        val gateway = FakeGateway { method, req ->
            when {
                method == "session.resume" && req.getJSONObject("params").has("omit_messages") ->
                    error(req, "invalid_params", 4001, "invalid_params")
                method == "prompt.submit" -> answer(req)
                else -> return@FakeGateway false
            }
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)
        assertEquals("ok", runner.turn(voiceTurn = false))
        assertEquals("ok", runner.turn(voiceTurn = false))
        assertEquals(listOf(true, false, false), gateway.paramsOfAll("session.resume").map { it.has("omit_messages") })
        assertFalse("session.create" in gateway.methods)
        assertEquals("s1", sessions.sessionId)
    }

    @Test
    fun preparedTurnSubmitsWithoutASecondResume() {
        val gateway = answering()
        val runner = GatewayTurnRunner(gateway, sessions)
        val prepared = runBlocking { withTimeout(20_000L) { runner.prepare(request) } }
        assertEquals("s1", prepared.sessionId)
        assertFalse(prepared.sessionCreated)
        assertEquals(1, gateway.connections)
        assertEquals(listOf("client.capabilities", "session.resume"), gateway.methods)

        var requestProviderCalls = 0
        val seenBeforeSubmit = mutableListOf<String>()
        val reply = runBlocking {
            withTimeout(20_000L) {
                runner.run(
                    requestProvider = {
                        requestProviderCalls++
                        request
                    },
                    promptText = "hi",
                    onDelta = { deltas.add(it) },
                    onStatus = {},
                    voiceTurn = true,
                    onConnected = { seenBeforeSubmit.add(gateway.methods.last()) },
                    prepared = prepared,
                )
            }
        }
        assertEquals("ok", reply)
        assertEquals(0, requestProviderCalls)
        assertEquals(1, gateway.connections)
        assertEquals(listOf("client.capabilities", "session.resume", "gateway.ping", "prompt.submit"), gateway.methods)
        assertEquals(listOf("gateway.ping"), seenBeforeSubmit)
        assertTrue(gateway.closed)
        assertFalse(gateway.cancelled)
    }

    @Test
    fun preparedTurnDoesNotCreateSessionUntilSubmit() {
        sessions.sessionId = ""
        val gateway = answering()
        val runner = GatewayTurnRunner(gateway, sessions)
        val prepared = runBlocking { withTimeout(20_000L) { runner.prepare(request) } }
        assertNull(prepared.sessionId)
        assertFalse(prepared.sessionCreated)
        assertEquals(listOf("client.capabilities"), gateway.methods)
        assertEquals("", sessions.sessionId)

        val reply = runBlocking {
            withTimeout(20_000L) {
                runner.run(request, "hi", { deltas.add(it) }, {}, voiceTurn = true, prepared = prepared)
            }
        }
        assertEquals("ok", reply)
        assertEquals(1, gateway.connections)
        assertEquals(listOf("client.capabilities", "gateway.ping", "session.create", "prompt.submit"), gateway.methods)
        assertEquals("s1", sessions.sessionId)
    }

    @Test
    fun closedOrCancelledOrDroppedPreparedTurnFallsBackToFreshConnection() {
        val breakers: List<Pair<String, (FakeGateway, PreparedTurn) -> Unit>> = listOf(
            "closed" to { _, p ->
                p.close()
                p.close() // idempotent
            },
            "cancelled" to { _, p ->
                p.cancel()
                p.cancel() // idempotent
            },
            "dropped" to { g, _ -> g.drop() },
        )
        for ((name, breakPrepared) in breakers) {
            sessions.sessionId = "s1"
            val gateway = answering()
            val runner = GatewayTurnRunner(gateway, sessions)
            val prepared = runBlocking { withTimeout(20_000L) { runner.prepare(request) } }
            breakPrepared(gateway, prepared)
            assertFalse(name, prepared.isUsable)

            val reply = runBlocking {
                withTimeout(20_000L) {
                    runner.run(request, "hi", {}, {}, prepared = prepared)
                }
            }
            assertEquals(name, "ok", reply)
            assertEquals(name, 2, gateway.connections)
            assertEquals(name, 2, gateway.paramsOfAll("session.resume").size)
        }
    }

    @Test
    fun preparedTurnFallsBackWhenSavedSessionIdWasClearedOrChanged() {
        val gateway = FakeGateway { method, req ->
            when (method) {
                "session.create" -> result(req, """{"session_id":"s2"}""")
                "prompt.submit" -> {
                    result(req, queued)
                    event("message.complete", """{"text":"ok"}""", "mine", 1, session = sessions.sessionId)
                }
                else -> return@FakeGateway false
            }
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)
        val prepared = runBlocking { withTimeout(20_000L) { runner.prepare(request) } }
        assertEquals("s1", prepared.sessionId)

        // New conversation / sign-out during listening clears the saved session id.
        sessions.clearSession()
        val reply = runBlocking {
            withTimeout(20_000L) {
                runner.run(request, "hi", {}, {}, prepared = prepared)
            }
        }
        assertEquals("ok", reply)
        assertEquals(2, gateway.connections)
        assertTrue("old prepared socket closed", gateway.closeCount >= 2)
        assertEquals("s2", sessions.sessionId)
        assertEquals("s2", gateway.paramsOf("prompt.submit").getString("session_id"))
        assertTrue("session.create" in gateway.methods)
    }

    @Test
    fun preparationFailureCancelsSocketAndDoesNotBreakTurn() {
        var failResume = true
        val gateway = FakeGateway { method, req ->
            when {
                method == "session.resume" && failResume -> error(req, "storage_unavailable", 5001, "storage_unavailable")
                method == "prompt.submit" -> answer(req)
                else -> return@FakeGateway false
            }
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)

        val prepared = runBlocking {
            val prep = TurnPreparation(
                scope = this,
                warm = {},
                prepare = { runner.prepare(request) },
            )
            prep.awaitAndTake()
        }
        assertNull(prepared)
        assertTrue(gateway.cancelled)
        assertEquals("s1", sessions.sessionId)

        failResume = false
        val reply = runBlocking {
            withTimeout(20_000L) {
                runner.run(request, "hi", {}, {}, prepared = prepared)
            }
        }
        assertEquals("ok", reply)
        assertEquals(2, gateway.connections)
    }

    @Test
    fun turnPreparationClosesUnusedSocketWhenCancelledInFlight() {
        val prepareStarted = CompletableDeferred<Unit>()
        val releasePrepare = CompletableDeferred<Unit>()
        val gateway = answering()
        val runner = GatewayTurnRunner(gateway, sessions)

        runBlocking {
            val prep = TurnPreparation(
                scope = this,
                warm = {},
                prepare = {
                    val ready = runner.prepare(request)
                    prepareStarted.complete(Unit)
                    // Simulate prepare returning just after close() ran.
                    withContext(NonCancellable) { releasePrepare.await() }
                    ready
                },
            )
            withTimeout(10_000L) { prepareStarted.await() }
            prep.close()
            releasePrepare.complete(Unit)
            assertNull(prep.awaitAndTake())
        }
        assertTrue(gateway.closed)
        assertFalse(gateway.cancelled)
    }

    @Test
    fun turnPreparationTransfersOwnershipOnAwaitAndTake() {
        val gateway = answering()
        val runner = GatewayTurnRunner(gateway, sessions)

        val taken = runBlocking {
            val prep = TurnPreparation(
                scope = this,
                warm = {},
                prepare = { runner.prepare(request) },
            )
            val result = prep.awaitAndTake()
            prep.close() // must not close the already-transferred prepared turn
            result
        }
        assertNotNull(taken)
        assertTrue(taken!!.isUsable)
        assertFalse(gateway.closed)
        assertFalse(gateway.cancelled)
        taken.close()
        assertTrue(gateway.closed)
    }

    @Test
    fun sessionClearedDuringInFlightResumeIsNotResurrected() {
        sessions.sessionId = "old"
        val gateway = FakeGateway { method, req ->
            if (method != "session.resume") return@FakeGateway false
            // User taps "New conversation" while session.resume is in flight.
            sessions.clearSession()
            result(req, """{"session_id":"tip"}""")
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)
        val prepared = runBlocking { withTimeout(20_000L) { runner.prepare(request) } }
        assertNull(prepared.sessionId)
        assertEquals("", sessions.sessionId)
        prepared.close()
    }

    @Test
    fun newerSessionSetDuringNotFoundResumeIsNotCleared() {
        sessions.sessionId = "old"
        val gateway = FakeGateway { method, req ->
            if (method != "session.resume") return@FakeGateway false
            sessions.sessionId = "newer"
            error(req, "not_found", 4001, "not_found")
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)
        val prepared = runBlocking { withTimeout(20_000L) { runner.prepare(request) } }
        assertNull(prepared.sessionId)
        assertEquals("newer", sessions.sessionId)
        prepared.close()
    }

    private fun GatewayTurnRunner.turnOn(prepared: PreparedTurn): String = runBlocking {
        withTimeout(20_000L) { run(request, "hi", {}, {}, prepared = prepared) }
    }

    private fun GatewayTurnRunner.prepareNow(): PreparedTurn = runBlocking {
        withTimeout(20_000L) { prepare(request) }
    }

    @Test
    fun aHealthyPreparedSocketIsPingedOnceAndReused() {
        val gateway = answering()
        val runner = GatewayTurnRunner(gateway, sessions)
        assertEquals("ok", runner.turnOn(runner.prepareNow()))
        assertEquals(1, gateway.connections)
        assertEquals(1, gateway.methods.count { it == "gateway.ping" })
        assertEquals(0, gateway.paramsOf("gateway.ping").length())

        assertEquals("ok", runner.turn(voiceTurn = false))
        assertEquals("a fresh socket needs no ping", 1, gateway.methods.count { it == "gateway.ping" })
    }

    @Test
    fun aSilentPreparedSocketIsReplacedBeforeTheSubmit() {
        val gateway = FakeGateway { method, req ->
            when (method) {
                "gateway.ping" -> Unit // the network is gone, but the socket has not noticed
                "prompt.submit" -> answer(req)
                else -> return@FakeGateway false
            }
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions, GatewayTimeouts(pingMs = 50L))
        assertEquals("ok", runner.turnOn(runner.prepareNow()))
        assertEquals(2, gateway.connections)
        assertEquals(1, gateway.cancelCount)
        assertEquals(1, gateway.paramsOfAll("prompt.submit").size)
        assertEquals(2, gateway.paramsOfAll("session.resume").size)
    }

    @Test
    fun aPreparedSocketThatDropsDuringThePingIsReplaced() {
        val gateway = FakeGateway { method, req ->
            when (method) {
                "gateway.ping" -> drop()
                "prompt.submit" -> answer(req)
                else -> return@FakeGateway false
            }
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)
        assertEquals("ok", runner.turnOn(runner.prepareNow()))
        assertEquals(2, gateway.connections)
    }

    @Test
    fun aGatewayThatDoesNotKnowPingIsStillAlive() {
        val gateway = FakeGateway { method, req ->
            when (method) {
                "gateway.ping" -> error(req, "unknown method", -32601)
                "prompt.submit" -> answer(req)
                else -> return@FakeGateway false
            }
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)
        assertEquals("ok", runner.turnOn(runner.prepareNow()))
        assertEquals(1, gateway.connections)
    }

    @Test
    fun sessionClearedDuringCreateIsNotSaved() {
        for (saved in listOf("", "stale")) {
            sessions.sessionId = saved
            val gateway = FakeGateway { method, req ->
                when (method) {
                    "session.resume" -> error(req, "not_found", 4001, "not_found")
                    "session.create" -> {
                        sessions.clearSession()
                        result(req, """{"session_id":"s1"}""")
                    }
                    "prompt.submit" -> answer(req)
                    else -> return@FakeGateway false
                }
                true
            }
            assertEquals("ok", runBlocking { run(gateway) })
            assertEquals("s1", gateway.paramsOf("prompt.submit").getString("session_id"))
            assertEquals("", sessions.sessionId)
        }
    }

    @Test
    fun sessionClearedDuringResumeIsNotContinued() {
        for (resumed in listOf("old", "tip")) { // unchanged, redirected
            sessions.sessionId = "old"
            val gateway = FakeGateway { method, req ->
                when (method) {
                    "session.resume" -> {
                        sessions.clearSession()
                        result(req, """{"session_id":"$resumed"}""")
                    }
                    "prompt.submit" -> answer(req)
                    else -> return@FakeGateway false
                }
                true
            }
            val runner = GatewayTurnRunner(gateway, sessions)
            val prepared = runner.prepareNow()
            assertNull(resumed, prepared.sessionId)
            prepared.close()

            sessions.sessionId = "old"
            assertEquals("ok", runner.turn(voiceTurn = false))
            assertEquals(resumed, "s1", gateway.paramsOf("prompt.submit").getString("session_id"))
            assertEquals(resumed, "", sessions.sessionId)
        }
    }

    @Test
    fun aFieldRefusedOnlyTogetherWithOthersIsStillSentNextTime() {
        var refuse = true
        val gateway = FakeGateway { method, req ->
            when {
                refuse && method == "prompt.submit" -> error(req, "invalid_params")
                method == "prompt.submit" -> answer(req)
                else -> return@FakeGateway false
            }
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)
        assertTrue(runCatching { runner.turn(voiceTurn = true) }.isFailure)
        refuse = false
        assertEquals("ok", runner.turn(voiceTurn = true))
        assertEquals(listOf(true, false, true), gateway.paramsOfAll("prompt.submit").map { it.has("voice_turn") })
    }

    @Test
    fun omitMessagesIsStillSentWhenTheResumeFailsWithoutItToo() {
        var refuse = true
        val gateway = FakeGateway { method, req ->
            when {
                refuse && method == "session.resume" -> error(req, "invalid_params")
                method == "prompt.submit" -> answer(req)
                else -> return@FakeGateway false
            }
            true
        }
        val runner = GatewayTurnRunner(gateway, sessions)
        assertTrue(runCatching { runner.turn(voiceTurn = false) }.isFailure)
        refuse = false
        assertEquals("ok", runner.turn(voiceTurn = false))
        assertEquals(listOf(true, false, true), gateway.paramsOfAll("session.resume").map { it.has("omit_messages") })
    }

    @Test
    fun anOversizedFrameFailsTheConnection() {
        val gateway = FakeGateway { method, _ ->
            if (method == "prompt.submit") {
                // android.util.Log only throws in JVM tests; the connection has failed by then.
                runCatching { receive(" ".repeat(GatewayConnection.MAX_FRAME_CHARS + 1)) }
                true
            } else {
                false
            }
        }
        assertEquals("Gateway frame too large", failure(gateway))
        assertTrue(gateway.cancelled)
    }

    /** A gateway that handles only [method] in its own way. */
    private fun on(method: String, action: FakeGateway.(org.json.JSONObject) -> Unit) =
        FakeGateway { name, req -> (name == method).also { if (it) action(req) } }

    private fun assertMayHaveRun(
        expected: Boolean,
        message: String,
        gateway: FakeGateway,
        timeouts: GatewayTimeouts = GatewayTimeouts(),
        voiceTurn: Boolean = false,
    ) {
        val e = exception(gateway, timeouts, voiceTurn)
        assertEquals(message, e.message)
        assertEquals(message, expected, e.mayHaveRun)
    }

    @Test
    fun failuresBeforeTheSubmitCannotHaveRun() {
        val short = GatewayTimeouts(readyMs = 50L, rpcMs = 50L)
        assertMayHaveRun(false, "Gateway did not become ready in time", FakeGateway(ready = false) { _, _ -> false }, short)
        assertMayHaveRun(false, "storage_unavailable", on("session.resume") { error(it, "storage_unavailable", 5001) })
        assertMayHaveRun(false, "WebSocket error: connection reset", on("session.resume") { drop() })
        assertMayHaveRun(false, "Timed out waiting for session.resume", on("session.resume") {}, short)
        sessions.sessionId = ""
        assertMayHaveRun(false, "no capacity", on("session.create") { error(it, "no capacity") })
    }

    @Test
    fun failuresAfterTheSubmitMayHaveRun() {
        val reset = "WebSocket error: connection reset"
        val short = GatewayTimeouts(rpcMs = 50L, stopMs = 50L)
        assertMayHaveRun(true, reset, on("prompt.submit") { drop() })
        assertMayHaveRun(true, "Timed out waiting for prompt.submit", on("prompt.submit") {}, short)
        assertMayHaveRun(true, reset, on("prompt.submit") { result(it, queued); drop() })
        assertMayHaveRun(
            true,
            "Hermes took too long to answer",
            on("prompt.submit") { result(it, queued) },
            GatewayTimeouts(turnMs = 100L, stopMs = 50L),
        )
        assertMayHaveRun(true, "Hermes returned an empty reply", on("prompt.submit") { answer(it, "") })
        for ((type, payload, message) in listOf(
            Triple("message.complete", """{"error":"boom","status":"error"}""", "boom"),
            Triple("run.failed", "{}", "Run failed"),
            Triple("run.cancelled", "{}", "Run cancelled"),
        )) {
            assertMayHaveRun(true, message, on("prompt.submit") { result(it, queued); event(type, payload, "mine", 1) })
        }
    }

    @Test
    fun aRefusedSubmitCannotHaveRun() {
        assertMayHaveRun(false, "queue_full", on("prompt.submit") { error(it, "queue_full") })
        val refusing = on("prompt.submit") { error(it, "invalid_params") }
        assertMayHaveRun(false, "invalid_params", refusing, voiceTurn = true)
        assertEquals(2, refusing.paramsOfAll("prompt.submit").size)
    }

    @Test
    fun onlyTheLastSubmitDecidesWhetherThePromptMayHaveRun() {
        val gateway = on("prompt.submit") {
            if (it.getJSONObject("params").has("voice_turn")) error(it, "invalid_params") else drop()
        }
        assertMayHaveRun(true, "WebSocket error: connection reset", gateway, voiceTurn = true)

        // The connection is lost right after the refusal, so the second submit is never sent.
        val lost = on("prompt.submit") { error(it, "invalid_params"); drop() }
        assertMayHaveRun(false, "WebSocket error: connection reset", lost, voiceTurn = true)
        assertEquals(1, lost.paramsOfAll("prompt.submit").size)
    }

    @Test
    fun hungPreparationIsGivenUpAndClosed() {
        val cancelled = CompletableDeferred<Unit>()
        val taken = runBlocking {
            val prep = TurnPreparation(
                scope = this,
                warm = {},
                prepare = {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                },
            )
            withTimeout(10_000L) { prep.awaitAndTake(timeoutMs = 50L).also { cancelled.await() } }
        }
        assertNull(taken)
    }

    @Test
    fun aTurnPreparedForACancelledCallerIsDropped() {
        val gateway = answering()
        val runner = GatewayTurnRunner(gateway, sessions)
        runBlocking {
            val ready = CountDownLatch(1)
            val caller = launch(start = CoroutineStart.UNDISPATCHED) {
                prepareOrCancel(Dispatchers.Default) { runner.prepare(request).also { ready.countDown() } }
            }
            // Holds this thread, on which the caller would resume, until the result is on its way.
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            Thread.sleep(100)
            caller.cancelAndJoin()
        }
        assertTrue(gateway.cancelled)
    }
}
