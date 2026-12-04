package com.tailconnector.app.root

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder

data class HttpResponse(
    val statusCode: Int,
    val statusMessage: String,
    val headers: Map<String, String>,
    val body: ByteArray
)

object LocalHttpClient {
    private const val LOCAL_HOST = "local-tailscaled.sock"
    private const val BUFFER_SIZE = 64 * 1024

    fun encodePathSegment(name: String): String {
        return URLEncoder.encode(name, "UTF-8").replace("+", "%20")
    }

    fun get(input: InputStream, output: OutputStream, path: String): HttpResponse {
        val req = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(LOCAL_HOST).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(req.toByteArray(Charsets.US_ASCII))
        output.flush()
        return readResponse(input)
    }

    fun postJson(
        input: InputStream,
        output: OutputStream,
        path: String,
        bodyJson: String
    ): HttpResponse {
        val bodyBytes = bodyJson.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("POST ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(LOCAL_HOST).append("\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
        return readResponse(input)
    }

    fun putStream(
        socketInput: InputStream,
        socketOutput: OutputStream,
        path: String,
        bodyInput: InputStream,
        totalBytes: Long,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit
    ): HttpResponse {
        val useKnownLength = totalBytes >= 0L
        val headers = buildString {
            append("PUT ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(LOCAL_HOST).append("\r\n")
            append("Content-Type: application/octet-stream\r\n")
            if (useKnownLength) {
                append("Content-Length: ").append(totalBytes).append("\r\n")
            } else {
                append("Transfer-Encoding: chunked\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        socketOutput.write(headers.toByteArray(Charsets.US_ASCII))

        val buf = ByteArray(BUFFER_SIZE)
        var sent = 0L
        var lastNotifyMs = 0L

        while (true) {
            val read = bodyInput.read(buf)
            if (read <= 0) break

            if (useKnownLength) {
                socketOutput.write(buf, 0, read)
            } else {
                val chunkHeader = Integer.toHexString(read) + "\r\n"
                socketOutput.write(chunkHeader.toByteArray(Charsets.US_ASCII))
                socketOutput.write(buf, 0, read)
                socketOutput.write("\r\n".toByteArray(Charsets.US_ASCII))
            }
            sent += read

            val now = System.currentTimeMillis()
            if (now - lastNotifyMs >= 200L) {
                lastNotifyMs = now
                onProgress(sent, totalBytes)
            }
        }

        if (!useKnownLength) {
            socketOutput.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        }
        socketOutput.flush()
        onProgress(sent, totalBytes)

        return readResponse(socketInput)
    }

    fun readResponse(input: InputStream): HttpResponse {
        val statusLine = readAsciiLine(input) ?: throw EOFException("Unexpected EOF reading HTTP status line")
        val parts = statusLine.split(" ", limit = 3)
        if (parts.size < 2) {
            throw IOException("Malformed HTTP status line: $statusLine")
        }
        val statusCode = parts[1].toIntOrNull()
            ?: throw IOException("Invalid HTTP status code: $statusLine")
        val statusMessage = parts.getOrElse(2) { "" }

        val headers = linkedMapOf<String, String>()
        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }

        val transferEncoding = headers["transfer-encoding"]?.lowercase()
        val contentLength = headers["content-length"]?.toLongOrNull()

        val bodyBytes = when {
            transferEncoding?.contains("chunked") == true -> readChunkedBody(input)
            contentLength != null -> readExactBytes(input, contentLength.toInt())
            else -> input.readBytes()
        }

        return HttpResponse(
            statusCode = statusCode,
            statusMessage = statusMessage,
            headers = headers,
            body = bodyBytes
        )
    }

    private fun readAsciiLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else out.toString("US-ASCII")
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.US_ASCII)
            }
            out.write(b)
            prev = b
        }
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray {
        if (count <= 0) return ByteArray(0)
        val result = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(result, offset, count - offset)
            if (read == -1) {
                throw EOFException("Unexpected EOF: expected $count bytes, got $offset")
            }
            offset += read
        }
        return result
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input) ?: throw EOFException("Unexpected EOF reading chunk size")
            val semi = sizeLine.indexOf(';')
            val hexLen = (if (semi >= 0) sizeLine.substring(0, semi) else sizeLine).trim()
            val chunkSize = hexLen.toIntOrNull(16)
                ?: throw IOException("Invalid chunk size: $sizeLine")
            if (chunkSize == 0) {
                // Consume optional trailer lines until empty line
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            val chunk = readExactBytes(input, chunkSize)
            out.write(chunk)
            // Consume CRLF after chunk payload
            readAsciiLine(input)
        }
        return out.toByteArray()
    }
}
