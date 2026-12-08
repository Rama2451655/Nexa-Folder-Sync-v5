package com.triovision.foldersync

import android.app.Application

/**
 * Starts the encrypted token store (Android Keystore, can take 100-500 ms) on a background thread
 * while the first screen is being inflated, so the app opens without a visible pause.
 */
class NexaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Thread({ Core.get(this) }, "nexa-warmup").start()
    }
}
