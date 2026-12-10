package com.aurora.player

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Mantém a música tocando com a tela apagada; só fica em primeiro plano enquanto toca. */
class PlayerService : Service() {
    companion object { @Volatile var inst: PlayerService? = null }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() { super.onCreate(); inst = this }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        Engine.init(this)
        val a = i?.action
        if (a == null) {
            val n = Engine.notif()
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(1, n)
            Engine.started = true
        } else Engine.cmd(a)
        return START_NOT_STICKY
    }

    /** Pausado: solta o primeiro plano, e a notificação pode ser dispensada sem voltar. */
    fun demote() { stopForeground(Service.STOP_FOREGROUND_DETACH); Engine.started = false }

    /** App fechado nos recentes: se não está tocando, encerra e some a notificação. */
    override fun onTaskRemoved(r: Intent?) {
        if (!Engine.isPlaying()) {
            Engine.shutdown()
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        super.onTaskRemoved(r)
    }

    override fun onDestroy() { inst = null; Engine.started = false; super.onDestroy() }
}
