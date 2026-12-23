package com.hermesvoice.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Header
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

    override fun onGetTemplate(): Template {
        val state = controller.state
        val paneBuilder = Pane.Builder()

        // Row 1: status
        val statusRow = Row.Builder().setTitle(statusLabel(state))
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
        addFittedTexts(statusRow, statusDetail)
        paneBuilder.addRow(statusRow.build())

        // Row 2: You
        if (state.userText.isNotBlank()) {
            val youRow = Row.Builder().setTitle(carContext.getString(R.string.car_row_you))
            addFittedTexts(youRow, state.userText)
            paneBuilder.addRow(youRow.build())
        }

        // Row 3: Hermes (+ the phone-action result as its second line). Keeping the exchange to
        // three rows matters: on an 800x480 car screen a fourth row falls below the fold and
        // Gearslip's pane does not scroll. No leading row images for the same reason.
        // While speaking, the row shows live captions: the latest lines of what was spoken so far.
        val captions = state.phase == CarPhase.SPEAKING && state.spokenText.isNotBlank()
        val hermesText = if (captions) state.spokenText else state.replyText
        if (hermesText.isNotBlank() || state.actionText.isNotBlank()) {
            val hermesRow = Row.Builder().setTitle(carContext.getString(R.string.car_row_hermes))
            if (hermesText.isNotBlank() && state.actionText.isNotBlank()) {
                addFittedTexts(hermesRow, hermesText, maxLines = 1, tail = captions)
                addFittedTexts(hermesRow, state.actionText, maxLines = 1)
            } else if (hermesText.isNotBlank()) {
                addFittedTexts(hermesRow, hermesText, tail = captions)
            } else {
                addFittedTexts(hermesRow, state.actionText, maxLines = 1)
            }
            paneBuilder.addRow(hermesRow.build())
        }

        // PaneTemplate validates its action strip against ACTIONS_CONSTRAINTS_SIMPLE (max 1 custom
        // title), so placing two titled actions there throws IllegalArgumentException at runtime.
        // Put the primary Talk/Stop button on the Pane body and the single "New chat" action in
        // the header's end action (API 7+, mirrored into the strip) or the legacy ActionStrip.
        paneBuilder.addAction(talkAction(state))

        val newChatAction = Action.Builder()
            .setTitle(carContext.getString(R.string.car_new_chat))
            .setIcon(icon(R.drawable.ic_car_new_chat))
            .setOnClickListener { controller.newConversation() }
            .build()

        val title = carContext.getString(R.string.car_title)
        val paneTemplate = PaneTemplate.Builder(paneBuilder.build())
        if (carContext.carAppApiLevel >= 7) {
            paneTemplate.setHeader(
                Header.Builder()
                    .setTitle(title)
                    .setStartHeaderAction(Action.APP_ICON)
                    .build()
            )
        } else {
            setLegacyTitle(paneTemplate, title)
        }
        // "New chat" stays in the legacy ActionStrip even with a Header: setHeader() mirrors the
        // header's end actions into the strip, and AARE 1.6.0 draws header end actions *and* the
        // strip, so an end header action would appear twice there. An empty header end list plus
        // the one strip action shows once on every host.
        setLegacyActionStrip(paneTemplate, newChatAction)
        return paneTemplate.build()
    }

    /** Pre-API-7 hosts understand only this header API; deprecated in the library. */
    @Suppress("DEPRECATION")
    private fun setLegacyTitle(builder: PaneTemplate.Builder, title: String) {
        builder.setTitle(title)
    }

    /** The single titled action a PaneTemplate allows in its strip (deprecated in the library). */
    @Suppress("DEPRECATION")
    private fun setLegacyActionStrip(builder: PaneTemplate.Builder, newChat: Action) {
        builder.setActionStrip(ActionStrip.Builder().addAction(newChat).build())
    }

    private fun talkAction(state: CarUiState): Action {
        // While thinking, it cancels the turn (see CarVoiceController.onTalk).
        val stops = state.phase == CarPhase.LISTENING || state.phase == CarPhase.THINKING
        val builder = Action.Builder()
            .setTitle(carContext.getString(if (stops) R.string.car_stop else R.string.car_talk))
            .setIcon(icon(if (stops) R.drawable.ic_car_stop else R.drawable.ic_car_mic))
            .setOnClickListener { controller.onTalk() }
        if (stops) {
            // Pane body actions (ACTIONS_CONSTRAINTS_BODY_WITH_PRIMARY_ACTION) may carry a
            // background colour without being primary.
            builder.setBackgroundColor(CarColor.RED)
        }
        if (carContext.carAppApiLevel >= 5) {
            builder.setEnabled(true)
        }
        return builder.build()
    }

    private fun icon(resId: Int): CarIcon =
        CarIcon.Builder(IconCompat.createWithResource(carContext, resId))
            .setTint(CarColor.DEFAULT)
            .build()

    /** Adds the first lines of [text], or with [tail] its last ones. */
    private fun addFittedTexts(
        row: Row.Builder,
        text: String,
        maxLines: Int = CarTexts.ROW_LINES_MAX,
        tail: Boolean = false,
    ) {
        val lines = if (tail) {
            CarTexts.lastLines(text, CarTexts.LINE_MAX, maxLines)
        } else {
            CarTexts.lines(text, CarTexts.LINE_MAX, maxLines)
        }
        lines.forEach { row.addText(it) }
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
