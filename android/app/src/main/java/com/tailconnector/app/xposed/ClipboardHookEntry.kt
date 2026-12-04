package com.tailconnector.app.xposed

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.UserHandle
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class ClipboardHookEntry : IXposedHookLoadPackage {

    companion object {
        private const val TARGET_PACKAGE = "com.tailconnector.app"
        private const val IMAGE_SYNC_RECEIVER = "com.tailconnector.app.clipboard.ImageSyncReceiver"
        private const val ACTION_REMOTE_IMAGE_RECEIVED = "com.tailconnector.app.action.REMOTE_IMAGE_RECEIVED"
        private const val ACTION_LOCAL_IMAGE_COPIED = "com.tailconnector.app.action.LOCAL_IMAGE_COPIED"
        private const val EXTRA_FROM_REMOTE = "com.tailconnector.from_remote"
        private const val TAG = "TailConnector-Xposed"
        private const val IPC_HOST = "127.0.0.1"
        private const val IPC_PORT = 19877
        private const val SYSTEM_UID = 1000
    }

    @Volatile
    private var serviceInstance: Any? = null

    private val isApplyingRemote = AtomicBoolean(false)
    private val bridgeStarted = AtomicBoolean(false)
    private val outgoingQueue = LinkedBlockingQueue<String>(64)

    @Volatile
    private var activeWriter: BufferedWriter? = null

    @Volatile
    private var handoffPort: Int = 0

    @Volatile
    private var handoffToken: String = ""

    @Volatile
    private var lastLocalImageUri: String = ""

    @Volatile
    private var lastLocalImageAtMs: Long = 0L

    private val reconnectWakeLock = Object()
    private val broadcastExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TailConnector-Broadcast").apply { isDaemon = true }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == TARGET_PACKAGE) {
            try {
                XposedHelpers.findAndHookMethod(
                    "$TARGET_PACKAGE.xposed.XposedStatus",
                    lpparam.classLoader,
                    "isModuleActive",
                    XC_MethodReplacement.returnConstant(true)
                )
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: failed to hook XposedStatus: ${t.message}")
            }
            return
        }

        if (lpparam.packageName == "android") {
            hookClipboardService(lpparam.classLoader)
        }
    }

    private fun hookClipboardService(classLoader: ClassLoader) {
        try {
            val serviceClass = XposedHelpers.findClass(
                "com.android.server.clipboard.ClipboardService",
                classLoader
            )

            XposedBridge.hookAllConstructors(
                serviceClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        serviceInstance = param.thisObject
                    }
                }
            )

            XposedBridge.hookAllMethods(
                serviceClass,
                "onStart",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        serviceInstance = param.thisObject
                        startIpcBridgeIfNeeded()
                    }
                }
            )

            // Fallback mode & image handoff support: allow TailConnector app background clipboard access
            XposedBridge.hookAllMethods(
                serviceClass,
                "clipboardAccessAllowed",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        if (args.any { it == TARGET_PACKAGE }) {
                            param.result = true
                        }
                    }
                }
            )

            // Suppress clipboard access toast for TailConnector itself
            XposedBridge.hookAllMethods(
                serviceClass,
                "showAccessNotificationLocked",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        if (args.any { it == TARGET_PACKAGE }) {
                            param.result = null
                        }
                    }
                }
            )

            // Native Daemon IPC: forward canonical ClipboardService writes to tailconnectord
            XposedBridge.hookAllMethods(
                serviceClass,
                "setPrimaryClipInternalLocked",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (serviceInstance == null) {
                            serviceInstance = param.thisObject
                        }
                        startIpcBridgeIfNeeded()

                        if (isApplyingRemote.get()) return
                        val args = param.args ?: return
                        // Hook only canonical (Clipboard, ClipData, int uid, String pkg) overload
                        if (args.size < 2 || args[1] !is ClipData) return

                        val clip = args[1] as ClipData
                        if (clip.itemCount == 0) return

                        val sourcePkg = args.firstOrNull { it is String } as? String
                        if (sourcePkg == TARGET_PACKAGE && isFromRemoteClip(clip.description)) {
                            return
                        }

                        val sensitive = isSensitiveClip(clip.description)
                        val item = clip.getItemAt(0)
                        val text = item.text?.toString()
                        if (!text.isNullOrEmpty()) {
                            enqueueLocalClip(text, sensitive, sourcePkg)
                            return
                        }

                        val uri = item.uri
                        if (uri != null && isImageClip(clip.description)) {
                            dispatchLocalImageCopied(uri.toString(), sensitive, sourcePkg)
                        }
                    }
                }
            )

            XposedBridge.log("$TAG: hooked ClipboardService successfully")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: ClipboardService hook failed: ${t.message}")
        }
    }

    private fun isFromRemoteClip(description: ClipDescription?): Boolean {
        val extras = description?.extras ?: return false
        return extras.getBoolean(EXTRA_FROM_REMOTE, false)
    }

    private fun isImageClip(description: ClipDescription?): Boolean {
        if (description == null) return false
        for (i in 0 until description.mimeTypeCount) {
            if (description.getMimeType(i).startsWith("image/", ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    private fun isSensitiveClip(description: ClipDescription?): Boolean {
        if (description == null) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val extras = description.extras
            if (extras != null && extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) {
                return true
            }
        }
        return false
    }

    private fun enqueueLocalClip(text: String, sensitive: Boolean, sourcePkg: String?) {
        try {
            val obj = JSONObject().apply {
                put("type", "local_clip")
                put("text", text)
                put("sensitive", sensitive)
                if (sourcePkg != null) put("source_pkg", sourcePkg)
            }
            val line = obj.toString()
            if (!outgoingQueue.offer(line)) {
                outgoingQueue.poll()
                outgoingQueue.offer(line)
            }
            synchronized(reconnectWakeLock) {
                reconnectWakeLock.notifyAll()
            }
        } catch (_: Throwable) {
        }
    }

    private fun startIpcBridgeIfNeeded() {
        if (!bridgeStarted.compareAndSet(false, true)) return

        val thread = Thread({
            val backoffsMs = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)
            var attempt = 0

            while (true) {
                var socket: Socket? = null
                try {
                    val s = Socket()
                    s.connect(InetSocketAddress(IPC_HOST, IPC_PORT), 2000)
                    s.tcpNoDelay = true
                    socket = s
                    attempt = 0

                    val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    activeWriter = writer

                    // Send handshake
                    writer.write("{\"type\":\"hello\"}\n")
                    writer.flush()

                    // Sender sub-thread for outgoing local_clip lines
                    val running = AtomicBoolean(true)
                    val senderThread = Thread({
                        try {
                            while (running.get()) {
                                val line = outgoingQueue.take()
                                if (!running.get()) break
                                writer.write(line)
                                writer.write("\n")
                                writer.flush()
                            }
                        } catch (_: Throwable) {
                        }
                    }, "TailConnector-IpcTx").apply {
                        isDaemon = true
                        start()
                    }

                    // Blocking read loop (zero CPU when idle)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        handleDaemonLine(line)
                    }

                    running.set(false)
                    senderThread.interrupt()
                } catch (_: Throwable) {
                } finally {
                    activeWriter = null
                    handoffPort = 0
                    handoffToken = ""
                    try {
                        socket?.close()
                    } catch (_: Throwable) {
                    }
                }

                val delayMs = backoffsMs[attempt.coerceAtMost(backoffsMs.lastIndex)]
                attempt++
                synchronized(reconnectWakeLock) {
                    try {
                        reconnectWakeLock.wait(delayMs)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }, "TailConnector-IpcBridge")

        thread.isDaemon = true
        thread.start()
    }

    private fun handleDaemonLine(line: String) {
        try {
            val obj = JSONObject(line)
            when (obj.optString("type")) {
                "hello_ack" -> {
                    handoffPort = obj.optInt("handoff_port", 0)
                    handoffToken = obj.optString("handoff_token", "")
                }
                "apply_clip" -> {
                    val text = obj.optString("text", "")
                    if (text.isNotEmpty()) {
                        applyRemoteClip(text)
                    }
                }
                "apply_image" -> {
                    val imageId = obj.optString("image_id", "")
                    val mime = obj.optString("mime", "")
                    val sha256 = obj.optString("sha256", "")
                    val origin = obj.optString("origin", "")
                    val size = obj.optInt("size", 0)
                    val port = obj.optInt("handoff_port", handoffPort)
                    val token = obj.optString("handoff_token", handoffToken)
                    if (imageId.isNotEmpty() && port > 0 && token.isNotEmpty()) {
                        val intent = Intent(ACTION_REMOTE_IMAGE_RECEIVED).apply {
                            putExtra("image_id", imageId)
                            putExtra("mime", mime)
                            putExtra("sha256", sha256)
                            putExtra("origin", origin)
                            putExtra("size", size)
                            putExtra("handoff_port", port)
                            putExtra("handoff_token", token)
                        }
                        broadcastExecutor.execute {
                            sendExplicitBroadcastToApp(intent)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to parse daemon message: ${t.message}")
        }
    }

    private fun dispatchLocalImageCopied(uriStr: String, sensitive: Boolean, sourcePkg: String?) {
        val port = handoffPort
        val token = handoffToken
        if (port <= 0 || token.isEmpty()) return

        val now = System.currentTimeMillis()
        if (uriStr == lastLocalImageUri && now - lastLocalImageAtMs < 300L) {
            return
        }
        lastLocalImageUri = uriStr
        lastLocalImageAtMs = now

        val intent = Intent(ACTION_LOCAL_IMAGE_COPIED).apply {
            putExtra("handoff_port", port)
            putExtra("handoff_token", token)
            putExtra("sensitive", sensitive)
            if (sourcePkg != null) putExtra("source_pkg", sourcePkg)
        }
        broadcastExecutor.execute {
            // Yield briefly so ClipboardService releases mLock before ImageSyncReceiver queries primaryClip.
            try {
                Thread.sleep(40)
            } catch (_: InterruptedException) {
            }
            sendExplicitBroadcastToApp(intent)
        }
    }

    private fun sendExplicitBroadcastToApp(intent: Intent) {
        val svc = serviceInstance ?: return
        val ctx = try {
            (XposedHelpers.callMethod(svc, "getContext") as? Context)
                ?: (XposedHelpers.getObjectField(svc, "mContext") as? Context)
        } catch (_: Throwable) {
            try {
                XposedHelpers.getObjectField(svc, "mContext") as? Context
            } catch (_: Throwable) {
                null
            }
        } ?: return

        intent.setClassName(TARGET_PACKAGE, IMAGE_SYNC_RECEIVER)
        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)

        val token = Binder.clearCallingIdentity()
        try {
            try {
                XposedHelpers.callMethod(ctx, "sendBroadcastAsUser", intent, UserHandle.getUserHandleForUid(0))
            } catch (_: Throwable) {
                ctx.sendBroadcast(intent)
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: failed to send image broadcast to app: ${t.message}")
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun applyRemoteClip(text: String) {
        val svc = serviceInstance ?: return
        isApplyingRemote.set(true)
        val token = Binder.clearCallingIdentity()
        try {
            val clip = ClipData.newPlainText("TailConnector", text)
            try {
                XposedHelpers.callMethod(svc, "setPrimaryClipInternal", clip, SYSTEM_UID)
            } catch (_: Throwable) {
                // Fallback if OEM altered setPrimaryClipInternal signature
                val clipboard = XposedHelpers.callMethod(svc, "getClipboardLocked", 0, 0)
                XposedHelpers.callMethod(
                    svc,
                    "setPrimaryClipInternalLocked",
                    clipboard,
                    clip,
                    SYSTEM_UID,
                    "android"
                )
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: applyRemoteClip failed: ${t.message}")
        } finally {
            Binder.restoreCallingIdentity(token)
            isApplyingRemote.set(false)
        }
    }
}
