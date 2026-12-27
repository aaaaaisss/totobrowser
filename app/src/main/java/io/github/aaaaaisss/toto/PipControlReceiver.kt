package io.github.aaaaaisss.toto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class PipControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val activity = MainActivity.activeInstance()
        when (intent.action) {
            MainActivity.ACTION_PIP_PLAY_PAUSE -> {
                if (activity == null) recordDropped(intent.action) else activity.handlePipPlayPause()
            }
            MainActivity.ACTION_PIP_SEEK_BACK, MainActivity.ACTION_PIP_SEEK_FORWARD -> {
                val seconds = intent.getIntExtra(MainActivity.EXTRA_PIP_SEEK_SECONDS, 0)
                if (seconds == 0) return
                if (activity == null) recordDropped(intent.action) else activity.handlePipSeek(seconds)
            }
            // 未知のactionは、seconds extraが付いていてもseekとして扱わない。
            else -> Unit
        }
    }

    private fun recordDropped(action: String?) {
        // PiPボタンが無反応だった理由（対象Activity不在）を後から追えるようにする。
        CrashDiagnostics.record("pip_control_dropped", "action=${action.orEmpty()}")
    }
}
