package com.hermesvoice.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.hermesvoice.R

class HermesCarScreen(
    carContext: CarContext,
    private val controller: CarVoiceController,
) : Screen(carContext) {

    init {
        controller.onStateChanged = { invalidate() }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                controller.cancelActive()
            }

            override fun onDestroy(owner: LifecycleOwner) {
                controller.onStateChanged = null
            }
        })
    }

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val state = controller.state
        val paneBuilder = Pane.Builder()

        // Row 1: Status
        val statusRow = Row.Builder()
            .setTitle(statusLabel(state))
        val hasExchange = state.userText.isNotBlank() ||
            state.replyText.isNotBlank() ||
            state.actionText.isNotBlank()
        val statusDetail = state.note.ifBlank {
            when {
                state.phase == CarPhase.ERROR -> state.hint
                state.phase == CarPhase.IDLE && !hasExchange -> state.hint
                else -> ""
            }
        }
        if (statusDetail.isNotBlank()) {
            CarScreenTexts.addFittedTexts(statusRow, statusDetail)
        }
        paneBuilder.addRow(statusRow.build())

        // Row 2: You
        if (state.userText.isNotBlank()) {
            val youRow = Row.Builder()
                .setTitle(carContext.getString(R.string.car_row_you))
            CarScreenTexts.addFittedTexts(youRow, state.userText)
            paneBuilder.addRow(youRow.build())
        }

        // Row 3: Hermes (+ the phone-action result as its second line). Keeping the exchange to
        // three rows matters: on an 800x480 car screen a fourth row falls below the fold and
        // Gearslip's pane does not scroll.
        if (state.replyText.isNotBlank() || state.actionText.isNotBlank()) {
            val hermesRow = Row.Builder()
                .setTitle(carContext.getString(R.string.car_row_hermes))
            val done = if (state.actionText.isNotBlank()) "✓ ${state.actionText}" else ""
            when {
                state.replyText.isNotBlank() && done.isNotEmpty() -> {
                    hermesRow.addText(CarTexts.fit(state.replyText, CarScreenTexts.LINE_MAX))
                    hermesRow.addText(CarTexts.fit(done, CarScreenTexts.LINE_MAX))
                }
                state.replyText.isNotBlank() -> CarScreenTexts.addFittedTexts(hermesRow, state.replyText)
                else -> hermesRow.addText(CarTexts.fit(done, CarScreenTexts.LINE_MAX))
            }
            paneBuilder.addRow(hermesRow.build())
        }

        val talkTitle = if (state.phase == CarPhase.LISTENING) {
            carContext.getString(R.string.car_stop)
        } else {
            carContext.getString(R.string.car_talk)
        }
        val micIcon = CarIcon.Builder(
            IconCompat.createWithResource(carContext, R.drawable.ic_stat_voice)
        ).setTint(CarColor.DEFAULT).build()

        val talkActionBuilder = Action.Builder()
            .setTitle(talkTitle)
            .setIcon(micIcon)
            .setOnClickListener { controller.onTalk() }
        if (carContext.carAppApiLevel >= 5) {
            talkActionBuilder.setEnabled(state.phase != CarPhase.THINKING)
        }
        // PaneTemplate.setActionStrip validates against ACTIONS_CONSTRAINTS_SIMPLE (max 1 custom
        // title), so placing two titled actions there throws IllegalArgumentException at runtime.
        // Put the primary Talk/Stop button on the Pane body and keep "New chat" in the ActionStrip.
        paneBuilder.addAction(talkActionBuilder.build())

        val newChatAction = Action.Builder()
            .setTitle(carContext.getString(R.string.car_new_chat))
            .setOnClickListener { controller.newConversation() }
            .build()

        val actionStrip = ActionStrip.Builder()
            .addAction(newChatAction)
            .build()

        return PaneTemplate.Builder(paneBuilder.build())
            .setTitle(carContext.getString(R.string.car_title))
            .setActionStrip(actionStrip)
            .build()
    }

    private fun statusLabel(state: CarUiState): String {
        val resId = when (state.phase) {
            CarPhase.LISTENING -> R.string.car_status_listening
            CarPhase.THINKING -> R.string.car_status_thinking
            CarPhase.SPEAKING -> R.string.car_status_speaking
            CarPhase.IDLE -> when (state.hint) {
                CarVoiceController.HINT_NOT_CONNECTED -> R.string.car_status_not_connected
                else -> R.string.car_status_ready
            }
            CarPhase.ERROR -> when {
                state.note.isBlank() && state.hint == CarVoiceController.HINT_NOT_CONNECTED ->
                    R.string.car_status_not_connected
                state.note.isBlank() && state.hint == CarVoiceController.HINT_MIC_NEEDED ->
                    R.string.car_status_mic_needed
                state.note.isBlank() && state.hint == CarVoiceController.HINT_CAR_MIC_OFF ->
                    R.string.car_status_car_mic_off
                else -> R.string.car_status_error
            }
        }
        return carContext.getString(resId)
    }
}

private object CarScreenTexts {
    const val LINE_MAX = 78

    fun addFittedTexts(row: Row.Builder, raw: String) {
        val collapsed = CarTexts.collapse(raw)
        if (collapsed.isEmpty()) return
        if (collapsed.length <= LINE_MAX) {
            row.addText(CarTexts.fit(collapsed, LINE_MAX))
            return
        }

        var maxEnd = 0
        while (maxEnd < collapsed.length) {
            val cp = collapsed.codePointAt(maxEnd)
            val count = Character.charCount(cp)
            if (maxEnd + count > LINE_MAX) break
            maxEnd += count
        }

        val spaceIdx = collapsed.lastIndexOf(' ', startIndex = (maxEnd - 1).coerceAtLeast(0))
        val splitAt = if (spaceIdx > 0) spaceIdx else maxEnd
        val first = collapsed.substring(0, splitAt).trimEnd()
        val remainder = collapsed.substring(splitAt).trimStart()

        if (first.isNotEmpty()) {
            row.addText(CarTexts.fit(first, LINE_MAX))
        }
        if (remainder.isNotEmpty()) {
            row.addText(CarTexts.fit(remainder, LINE_MAX))
        }
    }
}
