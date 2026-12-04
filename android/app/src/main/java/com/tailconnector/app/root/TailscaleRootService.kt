package com.tailconnector.app.root

import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.topjohnwu.superuser.ipc.RootService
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
        return candidates.firstOrNull { path ->
            val f = File(path)
            f.exists()
        }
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

    companion object {
        val DEFAULT_SOCKET_PATHS = listOf(
            "/data/adb/shellscaled/run/tailscaled.sock",
            "/data/adb/tailscale/run/tailscaled.sock",
            "/data/adb/tailscale/tmp/tailscaled.sock",
            "/var/run/tailscale/tailscaled.sock"
        )
    }
}
