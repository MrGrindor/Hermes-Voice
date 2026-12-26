package com.hermesvoice

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GatewayTurnTest {

    private fun parse(payload: String, streamed: String = "") = parseCompletion(JSONObject(payload), streamed)
    private fun failed(message: String) = TurnResult.Failed(message)

    @Test
    fun completedTurnIsAReply() {
        assertEquals(
            TurnResult.Reply(" Hi \n"),
            parse("""{"text":" Hi \n","outcome":"completed","status":"complete","error":null}"""),
        )
        assertEquals("older server", TurnResult.Reply("Hi"), parse("""{"text":"Hi"}"""))
    }

    @Test
    fun missingOrNullTextFallsBackToStreamedText() {
        assertEquals(TurnResult.Reply("streamed"), parse("""{"text":null,"status":"complete"}""", "streamed"))
        assertEquals(TurnResult.Reply("streamed"), parse("{}", "streamed"))
        assertEquals(TurnResult.Reply(""), parse("""{"text":null}"""))
    }

    @Test
    fun lostWorkerIsAFailure() {
        assertEquals(
            failed("Worker execution is unknown."),
            parse("""{"text":"Worker execution is unknown.","outcome":"unknown","status":"error"}"""),
        )
    }

    @Test
    fun failureInAnySingleFieldIsAFailure() {
        assertEquals(failed("Run failed"), parse("""{"text":null,"outcome":"failed"}""", "partial"))
        assertEquals(failed("Run failed"), parse("""{"status":"error","error":null}"""))
        assertEquals(failed("Boom"), parse("""{"text":"partial answer","error":"Boom"}"""))
        assertEquals(failed("Boom"), parse("""{"error":{"message":"Boom"}}"""))
        assertEquals(
            failed("Usage limit reached"),
            parse("""{"status":"error","text":"x","error_surface":{"message":"Usage limit reached"}}"""),
        )
    }

    @Test
    fun structuredErrorsStayFailuresButAreNotShown() {
        assertEquals(failed("Run failed"), parse("""{"error":[{"input":"secret"}]}"""))
        assertEquals(failed("Run failed"), parse("""{"error":{"message":{"input":"secret"}}}"""))
        assertEquals(failed("Run cancelled"), parse("""{"outcome":"cancelled","error":["secret"]}"""))
        assertEquals(failed("x".repeat(200)), parse("""{"error":"${"x".repeat(500)}"}"""))
        assertEquals(failed("x".repeat(200)), parse("""{"error":{"message":"${"x".repeat(500)}"}}"""))
    }

    @Test
    fun structuredSurfaceWarningAndTextGiveTheGenericMessageNotJson() {
        assertEquals(failed("Run failed"), parse("""{"status":"error","error_surface":{"message":{"input":"secret"}}}"""))
        assertEquals(failed("Run failed"), parse("""{"status":"error","warning":["secret"]}"""))
        assertEquals(failed("Run failed"), parse("""{"outcome":"failed","text":{"input":"secret"}}"""))
        assertEquals(
            failed("Run failed"),
            parse("""{"outcome":"failed","text":["secret"],"warning":{"input":"secret"}}"""),
        )
        assertEquals(
            failed("Run cancelled"),
            parse("""{"outcome":"cancelled","warning":{"input":"secret"},"text":{"input":"secret"}}"""),
        )
    }

    @Test
    fun aNonStringErrorIsAFailureWhateverItHolds() {
        for (error in listOf("""{}""", """{"message":null}""", """{"code":5}""", """["x"]""", "5", "true")) {
            assertEquals("error $error", failed("Run failed"), parse("""{"outcome":"completed","error":$error}"""))
        }
        assertEquals("a blank string is no error", TurnResult.Reply("Hi"), parse("""{"text":"Hi","error":"  "}"""))
    }

    @Test
    fun onlyStringMessagesOfRpcErrorsAreShown() {
        fun rpcError(message: String) =
            extractRpcError(JSONObject("""{"error":{"code":4001,"message":$message}}"""), "Prompt rejected")
        assertEquals("Prompt rejected (code 4001)", rpcError("""[{"input":"secret"}]"""))
        assertEquals("Prompt rejected (code 4001)", rpcError("""{"input":"secret"}"""))
        assertEquals("queue_full", rpcError("\"queue_full\""))
        assertEquals("x".repeat(200), rpcError("\"${"x".repeat(500)}\""))
    }

    @Test
    fun optStringValueOnlyReadsStrings() {
        val json = JSONObject("""{"s":"  abc ","null":null,"n":5,"b":true,"a":["x"],"o":{"x":"y"}}""")
        assertEquals("abc", json.optStringValue("s"))
        assertEquals("ab", json.optStringValue("s", maxLength = 2))
        for (key in listOf("null", "n", "b", "a", "o", "missing")) assertEquals(key, "", json.optStringValue(key))
    }

    @Test
    fun stoppedTurnNeverShowsThePartialAnswer() {
        assertEquals(failed("Run cancelled"), parse("""{"text":"","outcome":"cancelled"}"""))
        assertEquals(
            failed("Gateway restarting"),
            parse("""{"text":"half an","outcome":"cancelled","status":"interrupted","warning":"Gateway restarting"}"""),
        )
    }

    @Test
    fun nullFieldsNeverBecomeTheWordNull() {
        val json = JSONObject("""{"a":null,"b":"  x "}""")
        assertEquals("", json.optNonNullString("a"))
        assertEquals("", json.optRawString("a"))
        assertEquals("", json.optRawString("missing"))
        assertEquals("x", json.optNonNullString("b"))
        assertEquals("  x ", json.optRawString("b"))
    }

    private fun params(type: String, payload: String) =
        JSONObject().put("type", type).put("payload", JSONObject(payload))

    @Test
    fun nullDeltaSeparatesSegments() {
        val text = StreamedText()
        val turn = GatewayTurn(text) {}
        turn.submitting("s1")
        turn.admitted(JSONObject())
        for (payload in listOf("""{"text":"new"}""", """{"text":null}""", "{}", """{"text":""}""", """{"text":"text"}""")) {
            turn.onEvent(params("message.delta", payload))
        }
        assertEquals("new text", text.toString())
        turn.onEvent(params("message.delta", """{"text":"!"}"""))
        turn.onEvent(params("message.delta", "{}"))
        turn.onEvent(params("message.delta", """{"text":"?"}"""))
        assertEquals("a missing text is no boundary", "new text!?", text.toString())
    }

    @Test
    fun onlyTheNewestHeldEventsAreKept() = runBlocking {
        val text = StreamedText()
        val turn = GatewayTurn(text) {}
        turn.submitting("s1")
        repeat(GatewayTurn.MAX_HELD_EVENTS + 50) { turn.onEvent(params("message.delta", """{"text":"$it,"}""")) }
        turn.onEvent(params("message.complete", """{"text":"answer"}"""))
        turn.admitted(JSONObject())
        assertEquals("answer", turn.awaitReply())
        val kept = text.toString().trimEnd(',').split(',').map { it.toInt() }
        assertEquals((51 until GatewayTurn.MAX_HELD_EVENTS + 50).toList(), kept)
    }

    @Test
    fun activityIsSignalledPerAcceptedEventAndTheReplyEndsIt() = runBlocking {
        val turn = GatewayTurn(StreamedText()) {}
        turn.submitting("s1")
        turn.admitted(JSONObject()) // the admission itself is activity
        assertEquals(TurnWait.Activity, turn.awaitReplyOrActivity())
        turn.onEvent(params("message.delta", """{"text":"hi"}"""))
        assertEquals(TurnWait.Activity, turn.awaitReplyOrActivity())
        turn.onEvent(params("message.complete", """{"text":"answer"}"""))
        while (turn.awaitReplyOrActivity() is TurnWait.Activity) { /* drain the conflated signal */ }
        assertEquals("answer", turn.awaitReply())
    }

    @Test
    fun aFailedReplyFailsTheWaitToo() = runBlocking {
        val turn = GatewayTurn(StreamedText()) {}
        turn.submitting("s1")
        turn.admitted(JSONObject())
        turn.onEvent(params("run.failed", "{}"))
        try {
            while (turn.awaitReplyOrActivity() is TurnWait.Activity) { /* drain the conflated signal */ }
            turn.awaitReply()
            fail("expected the run.failed failure")
        } catch (e: HermesException) {
            assertEquals("Run failed", e.message)
        }
    }

    @Test
    fun eventsOfOtherTurnsDoNotSignalActivity() = runBlocking {
        val turn = GatewayTurn(StreamedText()) {}
        turn.submitting("s1")
        turn.admitted(JSONObject("""{"admission_id":"mine"}"""))
        assertEquals(TurnWait.Activity, turn.awaitReplyOrActivity()) // the admission
        turn.onEvent(params("message.delta", """{"text":"old"}""").put("admission_id", "other"))
        turn.onEvent(params("tool.start", "{}").put("session_id", "s2"))
        turn.onEvent(params("message.complete", """{"text":"answer"}""").put("admission_id", "mine"))
        while (turn.awaitReplyOrActivity() is TurnWait.Activity) { /* only our events count */ }
        assertEquals("answer", turn.awaitReply())
        assertTrue(turn.isFinished)
    }

    @Test
    fun deeplyNestedJsonIsInvalidInsteadOfACrash() {
        val depth = 200_000
        assertNull(parseJsonOrNull("{\"a\":".repeat(depth) + "1" + "}".repeat(depth)))
        assertNull(parseJsonOrNull("{\"a\":" + "[".repeat(depth)))
    }
}
