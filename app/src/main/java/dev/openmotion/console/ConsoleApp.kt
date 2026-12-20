package dev.openmotion.console

import android.app.Application

class ConsoleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
    }
}
