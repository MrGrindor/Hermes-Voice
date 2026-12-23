package com.hermesvoice

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceActionsRunTest {
    private val actions = listOf("a", "b", "c").map { DeviceAction(it, emptyMap()) }

    @Test
    fun actionsRunInOrder() = runBlocking {
        val results = executeInOrder(actions) { ActionResult(it.type, done = it.type != "b") }
        assertEquals(listOf(ActionResult("a", true), ActionResult("b", false), ActionResult("c", true)), results)
    }

    @Test
    fun cancellingStopsTheRemainingActions() = runBlocking {
        val ran = ArrayList<String>()
        lateinit var turn: Job
        turn = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            executeInOrder(actions) {
                ran.add(it.type)
                if (it.type == "b") turn.cancel()
                ActionResult(it.type, done = true)
            }
        }
        turn.join()
        assertTrue(turn.isCancelled)
        assertEquals(listOf("a", "b"), ran)
    }
}
