package com.remotetv

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process

/** Ends the app, and with it the TV connection, when it is removed from recent apps. */
class ExitService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopSelf()
        Process.killProcess(Process.myPid())
    }
}
