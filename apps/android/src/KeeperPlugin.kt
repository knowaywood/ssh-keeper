package io.sshkeeper.mobile

import android.app.Activity
import android.os.Handler
import android.os.Looper
import app.tauri.annotation.Command
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.Plugin
import app.tauri.plugin.PluginManager

@TauriPlugin
class KeeperPlugin(activity: Activity) : Plugin(activity) {
    private val main = Handler(Looper.getMainLooper())

    private fun dispatch(invoke: Invoke, action: (MainActivity) -> Unit) {
        main.post {
            val screen = PluginManager.activity as? MainActivity
            if (screen == null || screen.isFinishing || screen.isDestroyed) {
                invoke.reject("Screen not ready")
                return@post
            }
            try {
                action(screen)
            } catch (e: Exception) {
                invoke.reject("Action failed. Refresh the host list and try again.")
            }
        }
    }

    @Command
    fun snapshot(invoke: Invoke) = dispatch(invoke) {
        invoke.resolveObject(it.snapshot())
    }

    @Command
    fun perform(invoke: Invoke) = dispatch(invoke) {
        val args = invoke.getArgs()
        it.perform(args.getString("action"), args.getString("id"))
        invoke.resolve()
    }
}
