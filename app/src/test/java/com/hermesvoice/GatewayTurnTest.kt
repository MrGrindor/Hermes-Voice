package com.hermesvoice

import org.json.JSONObject
import org.junit.Assert.assertEquals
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
}
