package trawl.desktop.mcp

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PrintStream
import trawl.desktop.Platform

/**
 * Primary MCP transport: pure `stdio` (newline-delimited JSON-RPC 2.0 on stdin/stdout, zero network sockets).
 * All diagnostics and logs stay strictly on stderr so stdout carries only valid MCP JSON-RPC frames.
 */
class McpStdioServer(private val handler: McpProtocolHandler) {
  /** Reads newline-delimited JSON-RPC lines from [input] and writes responses to [output] until EOF. */
  fun serve(input: InputStream, output: OutputStream) {
    val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
    val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8))
    while (true) {
      val line = reader.readLine() ?: break
      if (line.isBlank()) continue
      val response = handler.handleJson(line)
      if (response != null) {
        writer.write(response)
        writer.write("\n")
        writer.flush()
      }
    }
  }
}

/** CLI entry point for `Trawl --mcp`: redirects `System.out` to `System.err` and serves pure MCP JSON-RPC over stdio. */
object McpStdioMain {
  fun run(args: Array<String>) {
    System.setProperty("java.awt.headless", "true")
    // Capture the real protocol stdout before redirecting System.out to stderr so no stray print/log corrupts JSON-RPC.
    val protocolOut: PrintStream = System.out
    System.setOut(System.err)

    var dataDirOverride: String? = null
    var noEmbed = false
    var i = 0
    while (i < args.size) {
      when (args[i]) {
        "--data-dir" -> if (i + 1 < args.size) { dataDirOverride = args[i + 1]; i += 2; continue }
        "--no-embed" -> noEmbed = true
      }
      i++
    }
    val dataDir = dataDirOverride?.takeIf { it.isNotBlank() }?.let(::File) ?: Platform.dataDir()
    StandaloneMcpBackend(dataDir, enableEmbeddings = !noEmbed).use { backend ->
      val handler = McpProtocolHandler(backend)
      McpStdioServer(handler).serve(System.`in`, protocolOut)
    }
    protocolOut.flush()
    System.err.flush()
    kotlin.system.exitProcess(0)
  }
}
