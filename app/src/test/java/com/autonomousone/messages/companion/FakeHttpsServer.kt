package com.autonomousone.messages.companion

import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import javax.net.ssl.SSLServerSocket

/** One HTTPS request as it arrived on the wire. Header names are lower case. */
data class Received(val method: String, val target: String, val headers: Map<String, String>, val body: String) {
    val path get() = target.substringBefore('?')
}

class Reply(
    val status: Int = 200,
    val body: String = "{}",
    val headers: Map<String, String> = mapOf("Content-Type" to "application/json"),
    /** When set, the response has no length and the writer owns the connection until it returns. */
    val stream: ((OutputStream) -> Unit)? = null,
)

/** A minimal in-process HTTPS server, one request per connection. */
class FakeHttpsServer(private val handle: (Received) -> Reply) : Closeable {
    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val socket = HandshakeCertificates.Builder().heldCertificate(certificate).build().sslContext()
        .serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("localhost")) as SSLServerSocket

    val origin = "https://localhost:${socket.localPort}"
    val requests: MutableList<Received> = Collections.synchronizedList(mutableListOf())

    val client: OkHttpClient = HandshakeCertificates.Builder()
        .addTrustedCertificate(certificate.certificate).build().let {
            OkHttpClient.Builder().sslSocketFactory(it.sslSocketFactory(), it.trustManager).build()
        }

    init {
        Thread {
            while (!socket.isClosed) {
                val connection = runCatching { socket.accept() }.getOrNull() ?: break
                Thread { runCatching { serve(connection) } }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun serve(connection: Socket) = connection.use {
        val input = BufferedInputStream(it.getInputStream())
        val start = line(input)?.split(' ') ?: return
        val headers = generateSequence { line(input)?.takeIf(String::isNotEmpty) }
            .associate { h -> h.substringBefore(':').lowercase() to h.substringAfter(':').trim() }
        val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
        var read = 0
        while (read < body.size) read += input.read(body, read, body.size - read).also { n -> check(n > 0) }
        val request = Received(start[0], start[1], headers, String(body))
        requests.add(request)
        val reply = handle(request)
        val out = it.getOutputStream()
        val bytes = reply.body.toByteArray()
        val head = buildString {
            append("HTTP/1.1 ${reply.status} X\r\nConnection: close\r\n")
            reply.headers.forEach { (name, value) -> append("$name: $value\r\n") }
            if (reply.stream == null) append("Content-Length: ${bytes.size}\r\n")
            append("\r\n")
        }
        out.write(head.toByteArray())
        reply.stream?.invoke(out) ?: out.write(bytes)
        out.flush()
    }

    private fun line(input: InputStream): String? {
        val text = StringBuilder()
        while (true) {
            val next = input.read()
            if (next < 0) return null
            if (next == '\n'.code) return text.toString().trimEnd('\r')
            text.append(next.toChar())
        }
    }

    override fun close() = socket.close()
}
