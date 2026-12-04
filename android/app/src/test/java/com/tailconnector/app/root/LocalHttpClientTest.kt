package com.tailconnector.app.root

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class LocalHttpClientTest {

    @Test
    fun getParsesContentLengthResponse() {
        val rawResponse = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: 11\r\n" +
                "\r\n" +
                "{\"ok\":true}"
            ).toByteArray(Charsets.US_ASCII)

        val out = ByteArrayOutputStream()
        val resp = LocalHttpClient.get(ByteArrayInputStream(rawResponse), out, "/localapi/v0/status")

        assertEquals(200, resp.statusCode)
        assertEquals("{\"ok\":true}", String(resp.body, Charsets.UTF_8))
        val sentReq = out.toString("US-ASCII")
        assertTrue(sentReq.startsWith("GET /localapi/v0/status HTTP/1.1\r\nHost: local-tailscaled.sock\r\n"))
    }

    @Test
    fun getParsesChunkedResponse() {
        val rawResponse = (
            "HTTP/1.1 200 OK\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n" +
                "5\r\nhello\r\n" +
                "6\r\n world\r\n" +
                "0\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)

        val out = ByteArrayOutputStream()
        val resp = LocalHttpClient.get(ByteArrayInputStream(rawResponse), out, "/localapi/v0/file-targets")

        assertEquals(200, resp.statusCode)
        assertEquals("hello world", String(resp.body, Charsets.UTF_8))
    }

    @Test
    fun putStreamSendsContentLengthAndReportsProgress() {
        val payload = "Taildrop payload test".toByteArray(Charsets.UTF_8)
        val socketInput = ByteArrayInputStream(
            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII)
        )
        val socketOutput = ByteArrayOutputStream()
        val progressEvents = mutableListOf<Pair<Long, Long>>()

        val resp = LocalHttpClient.putStream(
            socketInput = socketInput,
            socketOutput = socketOutput,
            path = "/localapi/v0/file-put/node123/" + LocalHttpClient.encodePathSegment("hello world.txt"),
            bodyInput = ByteArrayInputStream(payload),
            totalBytes = payload.size.toLong()
        ) { sent, total ->
            progressEvents.add(sent to total)
        }

        assertEquals(200, resp.statusCode)
        val sentBytes = socketOutput.toByteArray()
        val sentText = String(sentBytes, Charsets.UTF_8)
        assertTrue(sentText.startsWith("PUT /localapi/v0/file-put/node123/hello%20world.txt HTTP/1.1\r\n"))
        assertTrue(sentText.contains("Content-Length: ${payload.size}\r\n"))
        assertTrue(sentText.endsWith("Taildrop payload test"))
        assertArrayEquals(
            payload,
            sentBytes.copyOfRange(sentBytes.size - payload.size, sentBytes.size)
        )
        assertTrue(progressEvents.isNotEmpty())
        assertEquals(payload.size.toLong() to payload.size.toLong(), progressEvents.last())
    }

    @Test
    fun postJsonSendsBodyAndParsesResponse() {
        val rawResponse = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: 15\r\n" +
                "\r\n" +
                "{\"pulled\":true}"
            ).toByteArray(Charsets.US_ASCII)

        val out = ByteArrayOutputStream()
        val resp = LocalHttpClient.postJson(
            ByteArrayInputStream(rawResponse),
            out,
            "/control/pull",
            "{\"hello\":1}"
        )

        assertEquals(200, resp.statusCode)
        assertEquals("{\"pulled\":true}", String(resp.body, Charsets.UTF_8))
        val sent = out.toString("UTF-8")
        assertTrue(sent.startsWith("POST /control/pull HTTP/1.1\r\n"))
        assertTrue(sent.contains("Content-Length: 11\r\n"))
        assertTrue(sent.endsWith("{\"hello\":1}"))
    }
}
