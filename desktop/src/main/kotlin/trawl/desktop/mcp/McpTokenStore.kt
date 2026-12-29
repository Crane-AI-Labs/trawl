package trawl.desktop.mcp

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import trawl.desktop.OwnerOnlyPermissions

/**
 * Persists the cryptographically random 256-bit Bearer token used by the optional loopback-only HTTP MCP server
 * at `dataDir/mcp-token` with owner-only `0600` POSIX permissions ([OwnerOnlyPermissions]).
 *
 * The token is only generated/read when the user opts into MCP; when MCP is OFF no token file is required.
 */
class McpTokenStore(private val dataDir: File) {
  val file: File = File(dataDir, FILE_NAME)
  private val lock = Any()
  private val random = SecureRandom()

  /** Returns the persisted 256-bit hex token, creating and `0600`-hardening it atomically if absent or malformed. */
  fun readOrCreate(): String = synchronized(lock) {
    readExisting()?.also { OwnerOnlyPermissions.hardenFile(file) } ?: rotateLocked()
  }

  /** Reads the existing token if present and valid without creating one. */
  fun readExisting(): String? = synchronized(lock) {
    if (!file.isFile) return@synchronized null
    val raw = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return@synchronized null
    raw.takeIf { isValidFormat(it) }
  }

  /** Generates a brand-new 256-bit token and writes it atomically with `0600` permissions. */
  fun rotate(): String = synchronized(lock) { rotateLocked() }

  private fun rotateLocked(): String {
    dataDir.mkdirs()
    OwnerOnlyPermissions.hardenDir(dataDir)
    val bytes = ByteArray(TOKEN_BYTES)
    random.nextBytes(bytes)
    val token = bytes.joinToString("") { "%02x".format(it) }
    val part = File(dataDir, "$FILE_NAME.part")
    part.writeText("$token\n", Charsets.UTF_8)
    OwnerOnlyPermissions.hardenFile(part)
    Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    OwnerOnlyPermissions.hardenFile(file)
    return token
  }

  companion object {
    const val FILE_NAME = "mcp-token"
    const val TOKEN_BYTES = 32 // 256 bits
    const val TOKEN_HEX_LENGTH = TOKEN_BYTES * 2

    fun isValidFormat(token: String): Boolean =
      token.length == TOKEN_HEX_LENGTH && token.all { it in '0'..'9' || it in 'a'..'f' }

    /** Constant-time equality check to prevent timing side-channels on Bearer token verification. */
    fun matches(candidate: String?, expected: String): Boolean {
      if (candidate.isNullOrEmpty() || expected.isEmpty()) return false
      val a = candidate.toByteArray(Charsets.UTF_8)
      val b = expected.toByteArray(Charsets.UTF_8)
      if (a.size != b.size) return false
      return MessageDigest.isEqual(a, b)
    }
  }
}
