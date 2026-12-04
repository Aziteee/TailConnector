package com.tailconnector.app.root

import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.topjohnwu.superuser.ipc.RootService
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class TailscaleRootService : RootService() {

    private val transferExecutor: ExecutorService = Executors.newCachedThreadPool()
    private val activeSockets = ConcurrentHashMap<String, LocalSocket>()

    private val binder = object : ITailscaleBridge.Stub() {
        override fun detectSocketPath(customPath: String?): String {
            return resolveSocketPath(customPath).orEmpty()
        }

        override fun getStatusJson(socketPath: String?): String {
            val resolved = resolveSocketPath(socketPath)
                ?: throw IllegalStateException("tailscaled.sock not found")
            return executeGet(resolved, "/localapi/v0/status")
        }

        override fun getFileTargetsJson(socketPath: String?): String {
            val resolved = resolveSocketPath(socketPath)
                ?: throw IllegalStateException("tailscaled.sock not found")
            return executeGet(resolved, "/localapi/v0/file-targets")
        }

        override fun pushFile(
            transferId: String,
            socketPath: String?,
            targetStableId: String,
            fileName: String,
            pfd: ParcelFileDescriptor,
            totalBytes: Long,
            callback: ITransferCallback?
        ) {
            val resolved = resolveSocketPath(socketPath)
            if (resolved == null) {
                pfd.close()
                callback?.onComplete(false, "tailscaled.sock not found")
                return
            }

            transferExecutor.execute {
                val socket = LocalSocket()
                activeSockets[transferId] = socket
                try {
                    socket.connect(LocalSocketAddress(resolved, LocalSocketAddress.Namespace.FILESYSTEM))
                    socket.soTimeout = 30_000
                    val encodedName = LocalHttpClient.encodePathSegment(fileName)
                    val path = "/localapi/v0/file-put/$targetStableId/$encodedName"

                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { fileInput ->
                        val response = LocalHttpClient.putStream(
                            socketInput = socket.inputStream,
                            socketOutput = socket.outputStream,
                            path = path,
                            bodyInput = fileInput,
                            totalBytes = totalBytes
                        ) { sent, total ->
                            try {
                                callback?.onProgress(sent, total)
                            } catch (_: Throwable) {
                            }
                        }

                        if (response.statusCode in 200..299) {
                            callback?.onComplete(true, null)
                        } else {
                            val errBody = String(response.body, Charsets.UTF_8).trim()
                            callback?.onComplete(
                                false,
                                "HTTP ${response.statusCode}: ${errBody.ifEmpty { response.statusMessage }}"
                            )
                        }
                    }
                } catch (t: Throwable) {
                    try {
                        pfd.close()
                    } catch (_: Throwable) {
                    }
                    try {
                        callback?.onComplete(false, t.message ?: t.javaClass.simpleName)
                    } catch (_: Throwable) {
                    }
                } finally {
                    activeSockets.remove(transferId)
                    try {
                        socket.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        override fun cancelTransfer(transferId: String?) {
            if (transferId == null) return
            activeSockets.remove(transferId)?.let { socket ->
                try {
                    socket.shutdownInput()
                    socket.shutdownOutput()
                    socket.close()
                } catch (_: Throwable) {
                }
            }
        }

        override fun getDaemonModuleState(): String {
            val modDir = File(MODULE_DIR)
            val updateDir = File(MODULE_UPDATE_DIR)
            val installed = modDir.isDirectory && !File(modDir, "remove").exists()
            val enabled = installed && !File(modDir, "disable").exists()
            val pendingReboot = updateDir.isDirectory
            val ksuAvailable = findKsudBinary() != null

            val version = readModuleVersion(if (pendingReboot) updateDir else modDir)
            val (running, pid) = checkDaemonProcess()

            return JSONObject().apply {
                put("installed", installed)
                put("enabled", enabled)
                put("pendingReboot", pendingReboot)
                put("running", running)
                put("pid", pid)
                put("ksuAvailable", ksuAvailable)
                put("moduleVersion", version)
            }.toString()
        }

        override fun daemonControlRequest(method: String, path: String, bodyJson: String?): String {
            val socketFile = File(DAEMON_CONTROL_SOCKET)
            if (!socketFile.exists()) {
                throw IllegalStateException("tailconnectord control.sock not found")
            }
            val socket = LocalSocket()
            socket.use { s ->
                s.connect(LocalSocketAddress(DAEMON_CONTROL_SOCKET, LocalSocketAddress.Namespace.FILESYSTEM))
                s.soTimeout = 6000
                val resp = if (method.equals("POST", ignoreCase = true)) {
                    LocalHttpClient.postJson(s.inputStream, s.outputStream, path, bodyJson ?: "{}")
                } else {
                    LocalHttpClient.get(s.inputStream, s.outputStream, path)
                }
                if (resp.statusCode !in 200..299) {
                    val msg = String(resp.body, Charsets.UTF_8)
                    throw IOException("Control $method $path failed (${resp.statusCode}): $msg")
                }
                return String(resp.body, Charsets.UTF_8)
            }
        }

        override fun runDaemonCtl(action: String): String {
            val allowed = setOf("start", "stop", "restart", "status")
            if (action !in allowed) {
                return JSONObject().apply {
                    put("ok", false)
                    put("output", "Invalid action: $action")
                }.toString()
            }
            val ctlFile = File(MODULE_DIR, "ctl.sh")
            if (!ctlFile.exists()) {
                return JSONObject().apply {
                    put("ok", false)
                    put("output", "Module not installed at $MODULE_DIR")
                }.toString()
            }
            val (code, output) = runShellCommand(listOf("/system/bin/sh", ctlFile.absolutePath, action))
            return JSONObject().apply {
                put("ok", code == 0)
                put("output", output)
            }.toString()
        }

        override fun installKsuModule(zipPath: String): String {
            val ksud = findKsudBinary()
            val cmd = when {
                ksud != null -> listOf(ksud, "module", "install", zipPath)
                File("/system/bin/magisk").exists() || File("/sbin/magisk").exists() ->
                    listOf("magisk", "--install-module", zipPath)
                else -> return JSONObject().apply {
                    put("ok", false)
                    put("output", "Neither ksud nor magisk binary found on device")
                }.toString()
            }
            val (code, output) = runShellCommand(cmd)
            return JSONObject().apply {
                put("ok", code == 0)
                put("output", output)
            }.toString()
        }

        override fun uninstallKsuModule(): String {
            runDaemonCtl("stop")
            val ksud = findKsudBinary()
            val (code, output) = if (ksud != null) {
                runShellCommand(listOf(ksud, "module", "uninstall", MODULE_ID))
            } else {
                val removeFlag = File(MODULE_DIR, "remove")
                try {
                    removeFlag.createNewFile()
                    0 to "Marked module for removal on next reboot"
                } catch (t: Throwable) {
                    1 to (t.message ?: "Failed to mark module for removal")
                }
            }
            return JSONObject().apply {
                put("ok", code == 0)
                put("output", output)
            }.toString()
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        transferExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun resolveSocketPath(customPath: String?): String? {
        val candidates = buildList {
            if (!customPath.isNullOrBlank()) add(customPath.trim())
            addAll(DEFAULT_SOCKET_PATHS)
        }
        return candidates.firstOrNull { File(it).exists() }
    }

    private fun executeGet(socketPath: String, path: String): String {
        val socket = LocalSocket()
        socket.use { s ->
            s.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            s.soTimeout = 5000
            val resp = LocalHttpClient.get(s.inputStream, s.outputStream, path)
            if (resp.statusCode !in 200..299) {
                throw IOException("LocalAPI GET $path failed with HTTP ${resp.statusCode}")
            }
            return String(resp.body, Charsets.UTF_8)
        }
    }

    private fun findKsudBinary(): String? {
        return KSUD_CANDIDATES.firstOrNull { File(it).canExecute() }
    }

    private fun readModuleVersion(dir: File): String {
        val prop = File(dir, "module.prop")
        if (!prop.exists()) return ""
        return try {
            prop.readLines()
                .firstOrNull { it.startsWith("version=") }
                ?.substringAfter("version=")
                ?.trim()
                .orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun checkDaemonProcess(): Pair<Boolean, Int> {
        val pidFile = File(DAEMON_PID_FILE)
        if (!pidFile.exists()) return false to 0
        val pid = pidFile.readText().trim().toIntOrNull() ?: return false to 0
        val procComm = File("/proc/$pid/comm")
        if (!procComm.exists()) return false to 0
        val alive = try {
            procComm.readText().trim().contains("tailconnector")
        } catch (_: Throwable) {
            true
        }
        return alive to if (alive) pid else 0
    }

    private fun runShellCommand(cmd: List<String>): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val code = proc.waitFor()
            code to out
        } catch (t: Throwable) {
            1 to (t.message ?: t.javaClass.simpleName)
        }
    }

    companion object {
        const val MODULE_ID = "tailconnectord"
        const val MODULE_DIR = "/data/adb/modules/$MODULE_ID"
        const val MODULE_UPDATE_DIR = "/data/adb/modules_update/$MODULE_ID"
        const val DAEMON_DATA_DIR = "/data/adb/tailconnectord"
        const val DAEMON_PID_FILE = "$DAEMON_DATA_DIR/run/tailconnectord.pid"
        const val DAEMON_CONTROL_SOCKET = "$DAEMON_DATA_DIR/run/control.sock"

        val KSUD_CANDIDATES = listOf(
            "/data/adb/ksu/bin/ksud",
            "/data/adb/ksud",
            "/system/bin/ksud"
        )

        val DEFAULT_SOCKET_PATHS = listOf(
            "/data/adb/shellscaled/run/tailscaled.sock",
            "/data/adb/tailscale/run/tailscaled.sock",
            "/data/adb/tailscale/tmp/tailscaled.sock",
            "/var/run/tailscale/tailscaled.sock"
        )
    }
}
