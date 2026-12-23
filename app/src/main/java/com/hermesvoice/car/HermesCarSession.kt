package com.hermesvoice.car

import android.content.Intent
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

class HermesCarSession : Session() {
    override fun onCreateScreen(intent: Intent): Screen {
        val controller = CarVoiceController(carContext)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                controller.close()
            }
        })
        return HermesCarScreen(carContext, controller)
    }
}
