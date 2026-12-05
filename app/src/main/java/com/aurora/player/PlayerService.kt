package com.aurora.player

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Mantém o app vivo com a tela apagada e mostra o player na barra de notificações. */
class PlayerService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        Engine.init(this)
        val n = Engine.notif()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(1, n)
        Engine.started = true
        Engine.cmd(i?.action)
        return START_NOT_STICKY
    }

    override fun onDestroy() { Engine.started = false; super.onDestroy() }
}
