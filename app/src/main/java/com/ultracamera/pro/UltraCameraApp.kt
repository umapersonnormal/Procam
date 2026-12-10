package com.ultracamera.pro

import android.app.Application
import com.ultracamera.pro.capture.ProcessingQueue
import com.ultracamera.pro.settings.AppSettings

/** Application singletons: settings and the background processing queue (outlives activities). */
class UltraCameraApp : Application() {
    lateinit var settings: AppSettings
        private set
    lateinit var processing: ProcessingQueue
        private set

    override fun onCreate() {
        super.onCreate()
        settings = AppSettings(this)
        processing = ProcessingQueue(this, settings)
        processing.recoverPending()
    }
}
