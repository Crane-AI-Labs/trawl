package trawl.desktop.mcp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.URI
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Secondary opt-in MCP transport: loopback-only Streamable HTTP on `127.0.0.1:<port>`.
 *
 * Security invariants (D43 zero-external-network guarantee):
 *  - Only constructed and started when `Settings.mcpEnabled == true`.
 *  - Binds strictly to `InetAddress.getLoopbackAddress()` (`127.0.0.1`), NEVER `0.0.0.0`.
 *  - Rejects non-localhost `Host` and `Origin` headers with `403 Forbidden` (anti-DNS-rebinding & anti-CSRF).
 *  - Requires a cryptographically random 256-bit `Authorization: Bearer <token>` verified in constant time (`401 Unauthorized`).
 *  - Caps header block (16 KiB) and request body (1 MiB) with read timeouts so malformed clients cannot exhaust memory.
 */
class McpHttpServer(
  private val port: Int,
  private val tokenProvider: () -> String,
  private val handler: McpProtocolHandler,
  private val log: (String) -> Unit = {},
) : AutoCloseable {
  private val closed = AtomicBoolean(false)
  private var channel: ServerSocketChannel? = null
  private var workers: ExecutorService? = null
  private var acceptThread: Thread? = null

  /** Actual loopback port bound by the OS (equals [port] unless [port] == 0). */
  @Volatile var boundPort: Int = -1
    private set

  val isRunning: Boolean get() = !closed.get() && channel?.isOpen == true

  fun start(): Int {
    val loopback = InetAddress.getLoopbackAddress()
    check(loopback.isLoopbackAddress) { "MCP HTTP server may bind only to loopback" }
    val srv = ServerSocketChannel.open(StandardProtocolFamily.INET)
    try {
      srv.socket().reuseAddress = true
      srv.bind(InetSocketAddress(loopback, port), 16)
      val actual = (srv.localAddress as InetSocketAddress).port
      channel = srv
      boundPort = actual
      val pool = Executors.newFixedThreadPool(MAX_WORKERS) { r ->
        Thread(r, "trawl-mcp-http-worker").apply { isDaemon = true }
      }
      workers = pool
      acceptThread = Thread({ acceptLoop(srv, pool) }, "trawl-mcp-http-accept").apply {
        isDaemon = true
        start()
      }
      log("mcp http listening on 127.0.0.1:$actual")
      return actual
    } catch (t: Throwable) {
      runCatching { srv.close() }
      throw t
    }
  }

  private fun acceptLoop(srv: ServerSocketChannel, pool: ExecutorService) {
    while (!closed.get() && srv.isOpen) {
      val client = try {
        srv.accept()
      } catch (_: IOException) {
        break
      }
      if (closed.get()) {
        runCatching { client.close() }
        break
      }
      try {
        pool.execute { handleConnection(client) }
      } catch (_: Throwable) {
        runCatching { client.close() }
      }
    }
  }

  private fun handleConnection(client: SocketChannel) {
    client.use { ch ->
      runCatching {
        ch.socket().soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(Channels.newInputStream(ch), 8192)
        val output = Channels.newOutputStream(ch)
        processHttpRequest(input, output)
        // Graceful HTTP/1.1 half-close (RFC 7230 §6.6): drain small unread POST payloads after early 401/403
        // rejections and send TCP FIN before close() so clients never observe spurious ECONNRESET.
        runCatching { ch.shutdownOutput() }
        runCatching {
          ch.socket().soTimeout = 50
          val drain = ByteArray(4096)
          var drained = 0
          while (drained < 65_536) {
            val avail = input.available()
            if (avail <= 0) break
            val n = input.read(drain, 0, minOf(drain.size, avail))
            if (n <= 0) break
            drained += n
          }
        }
      }
    }
  }

  private fun processHttpRequest(input: InputStream, output: OutputStream) {
    val requestLine = readAsciiLine(input, MAX_LINE_BYTES) ?: return
    if (requestLine.isEmpty()) return
    val parts = requestLine.split(' ')
    if (parts.size < 3) {
      writeResponse(output, 400, "Bad Request", """{"error":"malformed request line"}""")
      return
    }
    val method = parts[0].uppercase(Locale.ROOT)
    val rawTarget = parts[1]
    val path = rawTarget.substringBefore('?')

    val headers = LinkedHashMap<String, String>()
    var headerBytes = requestLine.length
    while (true) {
      val line = readAsciiLine(input, MAX_LINE_BYTES) ?: run {
        writeResponse(output, 400, "Bad Request", """{"error":"truncated headers"}""")
        return
      }
      if (line.isEmpty()) break
      headerBytes += line.length + 2
      if (headerBytes > MAX_HEADER_BYTES) {
        writeResponse(output, 431, "Request Header Fields Too Large", """{"error":"headers too large"}""")
        return
      }
      val colon = line.indexOf(':')
      if (colon <= 0) {
        writeResponse(output, 400, "Bad Request", """{"error":"malformed header"}""")
        return
      }
      val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
      val value = line.substring(colon + 1).trim()
      headers[key] = value
    }

    // 1. Anti-DNS-rebinding: strict Host header validation (must be loopback).
    val host = headers["host"]
    if (!isAllowedHost(host, boundPort)) {
      writeResponse(output, 403, "Forbidden", """{"error":"forbidden host"}""")
      return
    }

    // 2. Anti-CSRF / anti-DNS-rebinding: strict Origin validation whenever Origin is present.
    val origin = headers["origin"]
    if (origin != null && !isAllowedOrigin(origin)) {
      writeResponse(output, 403, "Forbidden", """{"error":"forbidden origin"}""")
      return
    }

    // 3. Mandatory constant-time 256-bit Bearer token authentication.
    val auth = headers["authorization"]
    val bearer = if (auth != null && auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else null
    if (!McpTokenStore.matches(bearer, tokenProvider())) {
      writeResponse(
        output,
        401,
        "Unauthorized",
        """{"error":"unauthorized"}""",
        extraHeaders = mapOf("WWW-Authenticate" to """Bearer realm="trawl-mcp""""),
      )
      return
    }

    if (path != "/mcp" && path != "/") {
      writeResponse(output, 404, "Not Found", """{"error":"not found"}""")
      return
    }
    if (method != "POST") {
      writeResponse(
        output,
        405,
        "Method Not Allowed",
        """{"error":"method not allowed"}""",
        extraHeaders = mapOf("Allow" to "POST"),
      )
      return
    }

    val bodyBytes = try {
      readBody(input, headers)
    } catch (_: PayloadTooLargeException) {
      writeResponse(output, 413, "Payload Too Large", """{"error":"payload too large"}""")
      return
    } catch (_: IOException) {
      writeResponse(output, 400, "Bad Request", """{"error":"invalid body"}""")
      return
    }

    val bodyText = String(bodyBytes, Charsets.UTF_8)
    val responseJson = handler.handleJson(bodyText)
    if (responseJson == null) {
      writeResponse(output, 202, "Accepted", "")
    } else {
      writeResponse(output, 200, "OK", responseJson)
    }
  }

  private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
    val te = headers["transfer-encoding"]?.lowercase(Locale.ROOT)
    if (te != null && "chunked" in te) {
      return readChunkedBody(input)
    }
    val clRaw = headers["content-length"] ?: return ByteArray(0)
    val length = clRaw.toIntOrNull() ?: throw IOException("bad content-length")
    if (length < 0) throw IOException("negative content-length")
    if (length > MAX_BODY_BYTES) throw PayloadTooLargeException()
    val buf = ByteArray(length)
    var offset = 0
    while (offset < length) {
      val n = input.read(buf, offset, length - offset)
      if (n < 0) throw IOException("unexpected EOF")
      offset += n
    }
    return buf
  }

  private fun readChunkedBody(input: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    while (true) {
      val sizeLine = readAsciiLine(input, MAX_LINE_BYTES) ?: throw IOException("truncated chunk size")
      val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("bad chunk size")
      if (chunkSize == 0) {
        // Consume trailing CRLF / trailer lines until empty line.
        while (true) {
          val trailer = readAsciiLine(input, MAX_LINE_BYTES) ?: break
          if (trailer.isEmpty()) break
        }
        return out.toByteArray()
      }
      if (chunkSize < 0 || out.size() + chunkSize > MAX_BODY_BYTES) throw PayloadTooLargeException()
      val buf = ByteArray(chunkSize)
      var offset = 0
      while (offset < chunkSize) {
        val n = input.read(buf, offset, chunkSize - offset)
        if (n < 0) throw IOException("truncated chunk data")
        offset += n
      }
      out.write(buf)
      // Consume trailing CRLF after chunk payload.
      readAsciiLine(input, 4)
    }
  }

  private fun readAsciiLine(input: InputStream, maxLen: Int): String? {
    val out = ByteArrayOutputStream()
    var seenAny = false
    while (true) {
      val b = input.read()
      if (b < 0) return if (seenAny) out.toString(Charsets.ISO_8859_1) else null
      seenAny = true
      if (b == '\n'.code) break
      if (b != '\r'.code) {
        if (out.size() >= maxLen) throw IOException("line too long")
        out.write(b)
      }
    }
    return out.toString(Charsets.ISO_8859_1)
  }

  private fun writeResponse(
    output: OutputStream,
    status: Int,
    reason: String,
    body: String,
    extraHeaders: Map<String, String> = emptyMap(),
  ) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val sb = StringBuilder()
    sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
    if (bytes.isNotEmpty()) {
      sb.append("Content-Type: application/json; charset=utf-8\r\n")
    }
    sb.append("Content-Length: ").append(bytes.size).append("\r\n")
    sb.append("Cache-Control: no-store\r\n")
    sb.append("X-Content-Type-Options: nosniff\r\n")
    sb.append("Connection: close\r\n")
    for ((k, v) in extraHeaders) {
      sb.append(k).append(": ").append(v).append("\r\n")
    }
    sb.append("\r\n")
    output.write(sb.toString().toByteArray(Charsets.US_ASCII))
    if (bytes.isNotEmpty()) output.write(bytes)
    output.flush()
  }

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    runCatching { channel?.close() }
    channel = null
    runCatching { workers?.shutdownNow() }
    workers = null
    acceptThread = null
    boundPort = -1
  }

  private class PayloadTooLargeException : IOException("payload too large")

  companion object {
    const val MAX_WORKERS = 4
    const val SOCKET_TIMEOUT_MS = 10_000
    const val MAX_LINE_BYTES = 4096
    const val MAX_HEADER_BYTES = 16 * 1024
    const val MAX_BODY_BYTES = 1024 * 1024 // 1 MiB

    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "[::1]", "::1")

    /** Strict anti-DNS-rebinding Host validation: allows only loopback hosts (optionally with matching port). */
    fun isAllowedHost(hostHeader: String?, expectedPort: Int): Boolean {
      val raw = hostHeader?.trim()?.lowercase(Locale.ROOT) ?: return false
      if (raw.isEmpty() || raw.any { it.isWhitespace() || it == '/' || it == '@' }) return false
      val (host, portPart) = if (raw.startsWith("[")) {
        val end = raw.indexOf(']')
        if (end < 0) return false
        val h = raw.substring(0, end + 1)
        val rest = raw.substring(end + 1)
        val p = when {
          rest.isEmpty() -> null
          rest.startsWith(":") -> rest.substring(1)
          else -> return false
        }
        h to p
      } else {
        val colon = raw.indexOf(':')
        if (colon < 0) raw to null
        else if (raw.indexOf(':', colon + 1) >= 0) return false
        else raw.substring(0, colon) to raw.substring(colon + 1)
      }
      if (host !in LOOPBACK_HOSTS) return false
      if (portPart != null) {
        val p = portPart.toIntOrNull() ?: return false
        if (expectedPort > 0 && p != expectedPort) return false
        if (p !in 1..65535) return false
      }
      return true
    }

    /** Strict anti-DNS-rebinding Origin validation: accepts only `http://` or `https://` on loopback hosts. */
    fun isAllowedOrigin(originHeader: String): Boolean {
      val raw = originHeader.trim()
      if (raw.isEmpty() || raw == "null") return false
      val uri = runCatching { URI(raw) }.getOrNull() ?: return false
      val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
      if (scheme != "http" && scheme != "https") return false
      if (uri.userInfo != null) return false
      val host = uri.host?.lowercase(Locale.ROOT) ?: return false
      return host in LOOPBACK_HOSTS
    }
  }
}
