package com.hermesvoice.car

import android.content.Intent
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

class HermesCarSession : Session() {
    private var controller: CarVoiceController? = null

    override fun onCreateScreen(intent: Intent): Screen {
        val voiceCommandLaunch = intent.action == Intent.ACTION_VOICE_COMMAND
        val c = CarVoiceController(carContext)
        controller = c
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                c.close()
            }
        })
        val screen = HermesCarScreen(carContext, c)
        if (voiceCommandLaunch) {
            // A host that runs an assistant's car app from the voice button (AARE) starts this
            // session with ACTION_VOICE_COMMAND: listen straight away, like the phone app's
            // assistant gesture. Pressing the button while listening stops it, so this only
            // fires on a fresh launch.
            c.startListening()
        }
        return screen
    }

    override fun onNewIntent(intent: Intent) {
        // The same car app session, already created: a voice-button press while the tile is open
        // (and not listening) starts a new recording.
        if (intent.action == Intent.ACTION_VOICE_COMMAND) {
            val c = controller
            if (c != null && c.state.phase != CarPhase.LISTENING) {
                c.startListening()
                return
            }
        }
        super.onNewIntent(intent)
    }
}
