package com.example.overlay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.ipc.VirtualCamContract

class OverlayActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == VirtualCamContract.ACTION_OVERLAY_STOP) {
            FloatingControlService.stop(context)
        }
    }
}
