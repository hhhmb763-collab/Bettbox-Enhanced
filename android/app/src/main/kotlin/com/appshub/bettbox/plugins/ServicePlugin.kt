package com.appshub.bettbox.plugins

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.appshub.bettbox.ColdStart
import com.appshub.bettbox.GlobalState
import com.appshub.bettbox.RunState
import com.appshub.bettbox.models.VpnOptions
import com.appshub.bettbox.rootroute.RootAutoLaunch
import com.appshub.bettbox.rootroute.RootVpnRoute
import com.google.gson.Gson
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.CopyOnWriteArrayList

class ServicePlugin : FlutterPlugin, MethodChannel.MethodCallHandler {

    private lateinit var channel: MethodChannel
    private lateinit var appContext: android.content.Context

    companion object {
        private val activeChannels = CopyOnWriteArrayList<MethodChannel>()
        private val mainHandler = Handler(Looper.getMainLooper())
        private val gson = Gson()
        private const val TAG = "ServicePlugin"

        private fun notify(method: String, arguments: Any? = null) {
            mainHandler.post {
                activeChannels.forEach { ch ->
                    runCatching { ch.invokeMethod(method, arguments) }
                        .onFailure { Log.e(TAG, "$method notify error: ${it.message}") }
                }
            }
        }

        fun appWarn(tag: String, message: String) {
            Log.w(tag, message)
            notify("log", mapOf("level" to "warn", "message" to message))
        }

        fun appError(tag: String, message: String) {
            Log.e(tag, message)
            notify("log", mapOf("level" to "error", "message" to message))
        }

        fun notifyNetworkChanged() = notify("networkChanged")
        fun notifyVpnStartFailed() = notify("vpnStartFailed")
        fun notifyScreenStateChanged(isOn: Boolean) = notify("screenStateChanged", isOn)
        fun notifyRunStateChanged(state: RunState) {
            mainHandler.post {
                activeChannels.forEach { ch ->
                    runCatching { ch.invokeMethod("runStateChanged", state.name) }
                        .onFailure { Log.e(TAG, "runStateChanged notify error: ${it.message}") }
                }
            }
        }
    }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        appContext = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "service").apply {
            setMethodCallHandler(this@ServicePlugin)
        }
        activeChannels.add(channel)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        activeChannels.remove(channel)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "startVpn" -> handleStartVpn(call, result)
            "stopVpn" -> {
                VpnPlugin.handleStop(force = true)
                result.success(true)
            }
            "isSmartStopped" -> result.success(GlobalState.isSmartStopped)
            "requestSmartAutoStopCheck" -> {
                VpnPlugin.requestSmartAutoStopCheck()
                result.success(true)
            }
            "getLocalIpAddresses" -> result.success(VpnPlugin.getLocalIpAddresses())
            "getLocalGateways" -> result.success(VpnPlugin.getLocalGateways())
            "getNetworkInfo" -> result.success(VpnPlugin.getNetworkInfo())
            "getCurrentDns" -> result.success(VpnPlugin.getCurrentDns())
            "requestNotificationsPermission" -> {
                GlobalState.getCurrentAppPlugin()?.requestNotificationsPermission()
                result.success(true)
            }
            "syncColdStart" -> {
                ColdStart.save(
                    call.argument<String>("data") ?: "",
                    call.argument<String>("scriptProfile"),
                    call.argument<String>("scriptPath"),
                )
                result.success(true)
            }
            "coldStartReady" -> {
                ColdStart.onBuilt()
                result.success(true)
            }
            "status" -> result.success(GlobalState.currentRunState == RunState.START)
            "updateNotificationSpeed" -> {
                VpnPlugin.handleUpdateNotificationSpeed(
                    call.argument<String>("profileName") ?: "",
                    call.argument<String>("speedInfo") ?: ""
                )
                result.success(true)
            }
            "restoreNotification" -> {
                GlobalState.isSpeedNotificationEnabled = false
                VpnPlugin.restoreNotification()
                result.success(true)
            }
            "setHighPriorityNotification" -> {
                val enabled = call.argument<Boolean>("enabled") ?: false
                VpnPlugin.setHighPriorityNotification(enabled)
                result.success(true)
            }
            // Non-app processes via VPN (Bettbox Enhanced). su can block
            // on the KernelSU/Magisk grant prompt, so run off main thread.
            "rootCheck" -> runRoot(result) { RootVpnRoute.checkRoot() }
            "rootVpnRouteStart" -> runRoot(result) { RootVpnRoute.start() }
            "rootVpnRouteStop" -> runRoot(result) { RootVpnRoute.stop() }
            "rootVpnRouteCleanupStale" -> runRoot(result) { RootVpnRoute.cleanupStale() }
            "rootClonePackages" -> runRoot(result) { RootVpnRoute.clonePackages() }
            "rootCloneRouteStart" -> runRoot(result) {
                RootVpnRoute.startClone(
                    (call.argument<List<*>>("uids") ?: emptyList<Any>())
                        .mapNotNull { (it as? Number)?.toInt() },
                )
            }
            "rootCloneRouteStop" -> runRoot(result) { RootVpnRoute.stopClone() }
            "rootDiagnose" -> runRoot(result) {
                RootVpnRoute.diagnose(
                    (call.argument<List<*>>("uids") ?: emptyList<Any>())
                        .mapNotNull { (it as? Number)?.toInt() },
                )
            }
            "rootAutoLaunchSet" -> runRoot(result) {
                RootAutoLaunch.setEnabled(
                    appContext,
                    call.argument<Boolean>("enabled") ?: false,
                )
            }
            else -> result.notImplemented()
        }
    }

    private fun runRoot(
        result: MethodChannel.Result,
        action: () -> RootVpnRoute.Result,
    ) {
        Thread {
            val res = runCatching { action() }
                .getOrElse { RootVpnRoute.Result(false, it.message ?: "root error") }
            mainHandler.post { result.success(res.toMap()) }
        }.apply { isDaemon = true }.start()
    }

    private fun handleStartVpn(call: MethodCall, result: MethodChannel.Result) {
        val data = call.argument<String>("data")
        if (data.isNullOrBlank() || data == "null") {
            result.error("INVALID_ARGUMENT", "options data is null", null)
            return
        }
        runCatching { gson.fromJson(data, VpnOptions::class.java) }
            .onSuccess { options ->
                VpnPlugin.handleStart(options)
                result.success(true)
            }
            .onFailure { result.error("PARSE_ERROR", it.message, null) }
    }
}
