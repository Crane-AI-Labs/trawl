package trawl.desktop.mcp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import org.json.JSONObject

/**
 * Minimal loopback-only (`127.0.0.1`) MCP JSON-RPC client used by `Trawl --cli` / `trawl status|search|similar|excerpt`
 * to fast-path through an already-running Trawl Desktop GUI instance (reusing its warm mmap SQ8 vectors and loaded
 * EmbeddingGemma model for `< 100 ms` responses with zero extra RAM).
 *
 * Uses `SocketChannel.open(StandardProtocolFamily.INET)` strictly to `InetAddress.getLoopbackAddress()` —
 * zero external network calls, zero outbound web client primitives (D43).
 */
object LoopbackMcpClient {
  const val CONNECT_TIMEOUT_MS = 400
  const val READ_TIMEOUT_MS = 15_000
  const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024

  sealed interface CallResult {
    data class JsonRpc(val response: JSONObject) : CallResult
    data object Unavailable : CallResult
  }

  /**
   * Sends a single MCP JSON-RPC 2.0 `tools/call` request to `http://127.0.0.1:<port>/mcp` with the owner-only Bearer token.
   * Returns [CallResult.Unavailable] if the live GUI HTTP server is not running or cannot be reached within [connectTimeoutMs].
   */
  fun callTool(
    port: Int,
    token: String,
    toolName: String,
    arguments: JSONObject = JSONObject(),
    connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    readTimeoutMs: Int = READ_TIMEOUT_MS,
  ): CallResult {
    if (port !in 1..65535 || token.isBlank()) return CallResult.Unavailable
    val rpc = JSONObject()
      .put("jsonrpc", "2.0")
      .put("id", 1)
      .put("method", "tools/call")
      .put("params", JSONObject().put("name", toolName).put("arguments", arguments))
    val bodyBytes = rpc.toString().toByteArray(Charsets.UTF_8)
    val loopback = InetAddress.getLoopbackAddress()
    check(loopback.isLoopbackAddress) { "LoopbackMcpClient may connect only to loopback" }

    return try {
      SocketChannel.open(StandardProtocolFamily.INET).use { ch ->
        val sock = ch.socket()
        sock.soTimeout = readTimeoutMs
        sock.connect(InetSocketAddress(loopback, port), connectTimeoutMs)
        val out = Channels.newOutputStream(ch)
        val req = buildString {
          append("POST /mcp HTTP/1.1\r\n")
          append("Host: 127.0.0.1:").append(port).append("\r\n")
          append("Authorization: Bearer ").append(token).append("\r\n")
          append("Content-Type: application/json; charset=utf-8\r\n")
          append("Content-Length: ").append(bodyBytes.size).append("\r\n")
          append("Connection: close\r\n\r\n")
        }
        out.write(req.toByteArray(Charsets.US_ASCII))
        out.write(bodyBytes)
        out.flush()

        val input = BufferedInputStream(Channels.newInputStream(ch), 8192)
        val statusLine = readAsciiLine(input) ?: return CallResult.Unavailable
        val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: return CallResult.Unavailable
        var contentLength = -1
        while (true) {
          val line = readAsciiLine(input) ?: break
          if (line.isEmpty()) break
          val c = line.indexOf(':')
          if (c > 0 && line.substring(0, c).trim().equals("content-length", ignoreCase = true)) {
            contentLength = line.substring(c + 1).trim().toIntOrNull() ?: -1
          }
        }
        if (statusCode != 200) return CallResult.Unavailable
        val rawBody = readBody(input, contentLength)
        CallResult.JsonRpc(JSONObject(String(rawBody, Charsets.UTF_8)))
      }
    } catch (_: Throwable) {
      CallResult.Unavailable
    }
  }

  private fun readAsciiLine(input: InputStream): String? {
    val out = ByteArrayOutputStream()
    var seen = false
    while (true) {
      val b = input.read()
      if (b < 0) return if (seen) out.toString(Charsets.ISO_8859_1) else null
      seen = true
      if (b == '\n'.code) break
      if (b != '\r'.code) {
        if (out.size() >= 8192) throw IOException("header line too long")
        out.write(b)
      }
    }
    return out.toString(Charsets.ISO_8859_1)
  }

  private fun readBody(input: InputStream, contentLength: Int): ByteArray {
    if (contentLength >= 0) {
      if (contentLength > MAX_RESPONSE_BYTES) throw IOException("response too large")
      val buf = ByteArray(contentLength)
      var off = 0
      while (off < contentLength) {
        val n = input.read(buf, off, contentLength - off)
        if (n < 0) break
        off += n
      }
      return if (off == contentLength) buf else buf.copyOf(off)
    }
    val out = ByteArrayOutputStream()
    val tmp = ByteArray(8192)
    while (true) {
      val n = input.read(tmp)
      if (n < 0) break
      if (out.size() + n > MAX_RESPONSE_BYTES) throw IOException("response too large")
      out.write(tmp, 0, n)
    }
    return out.toByteArray()
  }
}
