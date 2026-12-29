package trawl.desktop.mcp

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure builders for ready-to-paste MCP client configs (Claude Desktop, Cursor, Antigravity `agy`, Claude Code)
 * and the Cloudflare-style 1-line AI-agent onboarding prompt.
 */
object McpConfig {
  const val SKILL_URL = "https://trawlsearch.com/skills/trawl-mcp/SKILL.md"
  const val AGENT_PROMPT =
    "Read $SKILL_URL and connect my local Trawl MCP server so you can search my indexed files privately on this computer."

  /** Standard `stdio` MCP server JSON snippet for Claude Desktop (`claude_desktop_config.json`) and Cursor (`.cursor/mcp.json`). */
  fun stdioConfigJson(executablePath: String): String {
    val server = JSONObject()
      .put("command", executablePath)
      .put("args", JSONArray().put("--mcp"))
    return JSONObject()
      .put("mcpServers", JSONObject().put("trawl", server))
      .toString(2)
      .replace("\\/", "/")
  }

  /** One-line CLI command for Antigravity (`agy`) using zero-socket stdio transport. */
  fun agyCliCommand(executablePath: String): String =
    "agy mcp add trawl -- ${quoteForShell(executablePath)} --mcp"

  /** One-line CLI command for Claude Code (`claude mcp add`) using zero-socket stdio transport. */
  fun claudeCodeCliCommand(executablePath: String, cliInstalled: Boolean = false): String {
    val bin = if (cliInstalled) "trawl" else quoteForShell(executablePath)
    return "claude mcp add trawl -- $bin --mcp"
  }

  /** Direct shell CLI examples (for Code Mode / Claude Code / shell scripts). */
  fun cliQuickExamples(executablePath: String): String {
    val bin = quoteForShell(executablePath)
    return "$bin status --json\n$bin search \"receipt from last week\" --json"
  }

  private fun quoteForShell(executablePath: String): String =
    if (executablePath.any { it.isWhitespace() || it == '\'' || it == '"' || it == '\\' }) {
      "\"" + executablePath.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    } else {
      executablePath
    }

  /** Loopback-only Streamable HTTP endpoint URL (strictly `127.0.0.1`). */
  fun httpEndpointUrl(port: Int): String = "http://127.0.0.1:$port/mcp"

  /** Optional loopback HTTP client JSON snippet with Bearer token header. */
  fun httpConfigJson(port: Int, token: String): String {
    val server = JSONObject()
      .put("url", httpEndpointUrl(port))
      .put("headers", JSONObject().put("Authorization", "Bearer $token"))
    return JSONObject()
      .put("mcpServers", JSONObject().put("trawl", server))
      .toString(2)
      .replace("\\/", "/")
  }
}
