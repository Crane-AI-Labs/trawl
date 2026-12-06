---
name: trawl-mcp
description: Connect to and query Trawl Desktop 1.3.0's strictly local, read-only MCP server (zero-external-network stdio or 127.0.0.1 loopback HTTP) so AI agents (Antigravity agy, Claude Desktop, Claude Code, Cursor, Codex, Windsurf) can search indexed files privately on the user's computer.
license: Apache-2.0
---

# Trawl Local MCP Server (`trawl-mcp`)

Trawl Desktop `1.3.0` exposes **5 strictly read-only MCP tools** (`trawl_status`, `trawl_search`, `trawl_read_excerpt`, `trawl_find_similar`, `trawl_folder_overview`) strictly on-device with zero external network access.

| Transport | Network Boundary | Best For |
| --- | --- | --- |
| **Pure `stdio` (`Trawl --mcp`)** | Strictly on-device, zero network sockets. OFF by default. | Local AI clients (Antigravity `agy`, Claude Code, Claude Desktop, Cursor, Windsurf, Codex) when App Lock is off |
| **Optional `127.0.0.1:<port>/mcp` Loopback HTTP** | Loopback-only (`127.0.0.1`), `Host`/`Origin` anti-DNS-rebinding checks, owner-only `0600` 256-bit Bearer token (`<dataDir>/mcp-token`). | Connecting while Trawl Desktop is running and unlocked (including when App Lock is enabled) |

---

## Step 1: Detect Trawl Desktop on This Computer

Check whether the Trawl Desktop executable is installed:

- **macOS:** `/Applications/Trawl.app/Contents/MacOS/Trawl`
- **Windows:** `%LOCALAPPDATA%\Programs\Trawl\Trawl.exe` (or `Trawl.exe` on `PATH`)
- **Linux:** `/opt/trawl/bin/Trawl`

Locate Trawl's local data directory (or `$TRAWL_HOME` if set):

- **macOS:** `~/Library/Application Support/Trawl`
- **Windows:** `%LOCALAPPDATA%\Trawl`
- **Linux:** `${XDG_DATA_HOME:-~/.local/share}/trawl`

If Trawl Desktop is not installed yet, direct the user to `https://trawlsearch.com/#desktop` (or `https://github.com/Crane-AI-Labs/trawl/releases/tag/v1.3.0`).

---

## Step 2: Respect User Consent & Privacy Gates

- **OFF by default (`mcpEnabled = false`):**
  1. Check `settings.json` inside Trawl's data directory for `"mcpEnabled": true`, **OR** verify via `trawl_status` after registering.
  2. If `"mcpEnabled"` is absent or `false` (or a tool call returns JSON-RPC error `-32002: Local MCP access is disabled`):
     - **NEVER** silently edit `settings.json` to enable MCP without user consent.
     - Ask the user plainly:
       > *"Please open Trawl Desktop -> **Settings -> AI Agent Access (MCP)** and switch **Enable local MCP access for AI assistants** ON, then let me know when you're ready."*
- **App Lock enforced (`-32001`):**
  - If a tool call returns JSON-RPC error `-32001: Trawl is locked — unlock Trawl to allow AI agent access`, ask the user to unlock Trawl Desktop.
  - Standalone `stdio` (`Trawl --mcp`) always fails closed while App Lock is enabled on disk in `privacy.json`; when App Lock is enabled, connect over the running unlocked app's `127.0.0.1:<port>/mcp` loopback HTTP endpoint.
- **Private & blurred files always excluded:**
  - Files marked sensitive, inside private or unchecked folders, or scored private-looking (`looksPrivate >= 0.9`) are unconditionally excluded from all MCP and CLI responses.
- **Never echo or commit local tokens:**
  - Never print `<dataDir>/mcp-token` into chat transcripts, logs, or version-controlled files.

---

## Step 3: Auto-Configure Your AI Client

### Preferred: `stdio` (`Trawl --mcp` — Zero Sockets)

#### Antigravity (`agy`)

```bash
# macOS
agy mcp add trawl -- /Applications/Trawl.app/Contents/MacOS/Trawl --mcp

# Linux
agy mcp add trawl -- /opt/trawl/bin/Trawl --mcp

# Windows (PowerShell)
agy mcp add trawl -- "$env:LOCALAPPDATA\Programs\Trawl\Trawl.exe" --mcp
```

#### Claude Code

```bash
# macOS
claude mcp add trawl -- /Applications/Trawl.app/Contents/MacOS/Trawl --mcp

# Linux
claude mcp add trawl -- /opt/trawl/bin/Trawl --mcp
```

#### Claude Desktop (`claude_desktop_config.json`) & Cursor (`.cursor/mcp.json`) / Windsurf / Codex

- macOS Claude Desktop path: `~/Library/Application Support/Claude/claude_desktop_config.json`
- Windows Claude Desktop path: `%APPDATA%\Claude\claude_desktop_config.json`

```json
{
  "mcpServers": {
    "trawl": {
      "command": "/Applications/Trawl.app/Contents/MacOS/Trawl",
      "args": ["--mcp"]
    }
  }
}
```

### Optional: Loopback HTTP (`127.0.0.1:<port>/mcp` on Running Unlocked Trawl Desktop)

When Trawl Desktop is running with **AI Agent Access (MCP)** ON, it listens strictly on `127.0.0.1:<port>/mcp` (default port `38411`, stored in `settings.json` as `mcpPort`), protected by strict `Host`/`Origin` anti-DNS-rebinding checks and an owner-only (`0600`) 256-bit Bearer token in `<dataDir>/mcp-token`:

```json
{
  "mcpServers": {
    "trawl": {
      "url": "http://127.0.0.1:38411/mcp",
      "headers": {
        "Authorization": "Bearer <contents-of-mcp-token>"
      }
    }
  }
}
```

> If a local token is ever exposed, ask the user to click **Rotate token** in **Trawl -> Settings -> AI Agent Access (MCP)**.

---

## Step 4: Shell CLI Fast Path (Zero-Overhead Scripting)

For shell / scripting agents (Claude Code, Antigravity, Codex), you can either use MCP **or** call Trawl Desktop's thin read-only CLI directly (`Trawl status`, `Trawl search`, `Trawl similar`, `Trawl excerpt`, `Trawl mcp`). Every subcommand opens the local SQLite index strictly read-only (`PRAGMA query_only = ON`, zero network sockets) and enforces the exact same consent (`mcpEnabled`), App Lock, and private/blurred-file exclusion gates:

```bash
# Check index counts, watched roots, and model readiness
/Applications/Trawl.app/Contents/MacOS/Trawl status --json

# Hybrid semantic + keyword search
/Applications/Trawl.app/Contents/MacOS/Trawl search "Q3 solar invoice" --kind documents --limit 15 --json

# Find visually or semantically similar indexed files
/Applications/Trawl.app/Contents/MacOS/Trawl similar "/path/to/indexed/file.pdf" --limit 8 --json

# Read a bounded excerpt centered on matching query terms
/Applications/Trawl.app/Contents/MacOS/Trawl excerpt "/path/to/indexed/file.pdf" --query "payment terms" --max-chars 2000 --json
```

---

## Step 5: Canonical 5-Tool Reference & Best-Practice Query Patterns

All 5 tools are strictly read-only (`readOnlyHint: true`, `destructiveHint: false`):

### 1. `trawl_status()`
Check index readiness first so you know indexed counts by kind, watched roots, model/embedder readiness, and privacy status.

### 2. `trawl_search(query, kind?, dateRange?, limit?)`
Hybrid semantic + full-text keyword search over documents, PDFs, Office files, screenshots (OCR), photos, videos, and audio transcripts.
- **Parameters:**
  - `query` (string, required)
  - `kind` (optional): `"all"` | `"photos"` | `"screenshots"` | `"documents"` | `"videos"` | `"audio"` (default `"all"`)
  - `dateRange` (optional): `"any"` | `"today"` | `"week"` | `"month"` | `"year"` (default `"any"`)
  - `limit` (optional integer): `1..50` (default `10`)
- **Returns:** ranked `results[]` with `id`, `name`, `path`, `kind`, `sizeBytes`, `modifiedMs`, `snippet?`, `momentMs?`, `page?`, `matchReason` (`"words"` | `"meaning"` | `"both"`).
- **Best practices:**
  - Combine natural-language scene/intent with exact terms (e.g. `"wifi password screenshot"`, `"Q3 invoice total"`, `"voice note about rent"`, `"dog on beach at sunset"`).
  - Narrow with `kind` and `dateRange` when the user mentions a type or timeframe.
  - Keep `limit` compact (`5`–`15`) to preserve context budget.

### 3. `trawl_read_excerpt(path, maxChars?, offset?)`
Read a bounded extracted text / OCR / PDF / Office / speech transcript excerpt directly from Trawl's index.
- **Parameters:**
  - `path` (string, required — path returned by `trawl_search` or `trawl_find_similar`)
  - `maxChars` (optional integer): `256..16000` (default `4000`)
  - `offset` (optional integer): character offset for paginated reading of longer files
- **Best practices:**
  - Prefer `trawl_read_excerpt` over reading giant raw PDFs, spreadsheets, or binaries from disk.
  - Respect refusals cleanly (`File is not accessible via MCP`): never attempt to read paths outside the index or excluded for privacy.

### 4. `trawl_find_similar(path, limit?)`
Find nearest-neighbor visually or semantically similar files to an already-indexed seed file across modalities.
- **Parameters:**
  - `path` (string, required — path to an indexed file)
  - `limit` (optional integer): `1..25` (default `8`)
- **Best practices:**
  - Use after `trawl_search` to discover related photos, matching receipts/invoices, duplicate screenshots, or thematically linked documents.

### 5. `trawl_folder_overview(path, limit?)`
Inspect counts by file kind, date range, subfolders, and recent non-private files inside an indexed folder without scanning raw directories outside Trawl's allowed scope.
- **Parameters:**
  - `path` (string, required — indexed folder path)
  - `limit` (optional integer): sample file count cap
