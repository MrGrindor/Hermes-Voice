package com.hermesvoice

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun deeplyNestedJsonIsInvalidInsteadOfACrash() {
        val depth = 200_000
        assertNull(parseJsonOrNull("{\"a\":".repeat(depth) + "1" + "}".repeat(depth)))
        assertNull(parseJsonOrNull("{\"a\":" + "[".repeat(depth)))
    }
}
