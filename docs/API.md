# SigmaRCON Plugin API Reference

The plugin runs an HTTP server on port **6031** (configurable in `config.yml`).

---

## Authentication

Every `/api/*` request must include the header:

```
Authorization: Bearer <your-api-token>
```

If the token is still `CHANGE_ME_TO_A_LONG_RANDOM_STRING`, all requests return `401`.
Root `/` and `/api/health` do **not** require authentication.

---

## Error Responses

All errors are JSON:

```json
{"error": "unauthorized"}       // 401 — missing or wrong token
{"error": "use POST"}           // 405 — wrong HTTP method
{"error": "missing 'command'"}  // 400 — missing required field
{"error": "internal error"}     // 500 — server error
```

---

## Endpoints

### `GET /` — Verification Page (no auth)

Returns an HTML page showing the plugin is alive. Use this to verify the plugin is running.

### `GET /api/health` — Health Check (no auth)

```json
{"status": "ok"}
```

---

### `GET /api/players` — Online Players

```json
{
  "players": [
    {
      "name": "Steve",
      "uuid": "853c80ef-3c37-49fd-aa49-938b674adae6",
      "world": "world",
      "x": 100.5,
      "y": 64.0,
      "z": -200.3,
      "yaw": 90.0,
      "pitch": 0.0,
      "health": 20.0,
      "maxHealth": 20.0,
      "gamemode": "SURVIVAL",
      "heldItem": "DIAMOND_SWORD"
    }
  ]
}
```

---

### `GET /api/commands` — Available Commands

Returns all registered commands + aliases (deduplicated, sorted, capped at 2000).

```json
{
  "commands": ["ban", "ban-ip", "give", "kick", "list", "say", "tp", "whitelist", ...]
}
```

---

### `POST /api/console` — Run Console Command

Body (JSON or plain text):

```json
{"command": "say Hello world"}
```

or plain text body: `say Hello world`

Commands with `/` prefix are auto-stripped (`/say hi` becomes `say hi`).

**Response (success):**

```json
{"ok": true, "command": "say Hello world"}
```

**Response (timeout > 5s):**

```json
{"ok": true, "note": "command dispatched, confirmation timed out"}
```

---

### `GET /api/console/stream` — SSE Console Feed

Returns `text/event-stream`. Each event:

```
data: [12:00:00] Server joined the game

data: {"type":"chat","player":"Steve","uid":"...","message":"hi","world":"world"}

```

Plain lines are server log lines. JSON events with `"type":"chat"` are player messages.

The plugin keeps the connection alive with `: keep-alive` comment lines every 15 seconds.

---

### `GET /api/log?lines=120` — Recent Console Lines

Returns the last N lines from the ring buffer (default 120, max 500).

```json
{
  "lines": [
    "[12:00:00] Server started",
    "[12:00:01] Done (1.2s)!"
  ]
}
```

---

### `GET /api/memory` — JVM Memory Usage

```json
{
  "usedMb": 512,
  "allocatedMb": 1024,
  "maxMb": 4096
}
```

---

### `GET /api/chunks` — TPS & Hot Chunks

```json
{
  "tps": 19.8,
  "hotChunks": [
    {"world": "world", "x": 100, "z": -200, "mspt": 55.2}
  ]
}
```

---

### `GET /api/lastseen` — Last Seen Players

Returns last known location for every player ever tracked (online or offline).

```json
{
  "players": {
    "Steve": {
      "world": "world",
      "x": 100.5,
      "y": 64.0,
      "z": -200.3,
      "lastSeen": 1726130000000
    }
  }
}
```

---

### `GET /api/inventory?player=Steve` — Player Inventory

Returns main inventory (36 slots), armor (4 slots), and offhand.

```json
{
  "player": "Steve",
  "main": [
    {"slot": 0, "empty": true},
    {"slot": 1, "empty": false, "material": "DIAMOND_SWORD", "count": 1, "displayName": "Diamond Sword"}
  ],
  "armor": [
    {"slot": 36, "empty": false, "material": "IRON_BOOTS", "count": 1, "displayName": "Iron Boots", "armorSlot": "boots"},
    {"slot": 37, "empty": true, "armorSlot": "leggings"},
    {"slot": 38, "empty": true, "armorSlot": "chestplate"},
    {"slot": 39, "empty": true, "armorSlot": "helmet"}
  ],
  "offhand": {"slot": -1, "empty": true}
}
```

### `POST /api/inventory/give?player=Steve&item=DIAMOND_SWORD&count=1`

Give an item to a player (material name from Bukkit `Material` enum, count 1-64).

```json
{"ok": true}
```

### `POST /api/inventory/clear-slot?player=Steve&slot=0`

Clear a single inventory slot. Use `slot=-1` for offhand.

```json
{"ok": true}
```

---

### `GET /api/files?path=` — List Directory or Read File

- **Directory:** returns `{"path":"plugins","type":"directory","entries":[...]}`
- **File (< 2MB):** returns `{"path":"plugins/SigmaRCON/config.yml","type":"file","size":1234,"content":"..."}`
- **File (> 2MB):** returns `{"path":"...","type":"file","size":5242880,"note":"file too large for inline preview, use /api/files/download"}`

Directory entry:

```json
{
  "name": "plugins",
  "type": "directory",
  "size": 0,
  "modified": 1726130000000
}
```

### `POST /api/files?path=new-file.txt` — Write File

Raw body = file content. Overwrites the file.

```json
{"ok": true, "path": "new-file.txt", "bytesWritten": 42}
```

### `POST /api/files/create?path=logs&type=directory` — Create File or Directory

```json
{"ok": true, "path": "logs"}
```

### `POST /api/files/upload?path=plugins/myfile.jar` — Upload Binary File

Raw body = raw bytes (multipart not supported).

```json
{"ok": true, "path": "plugins/myfile.jar", "bytesWritten": 65536}
```

Max size: `files.max-upload-size-mb` (default 50 MB). Exceeds returns `413`.

### `GET /api/files/download?path=plugins/myfile.jar` — Download File

Returns `application/octet-stream` with `Content-Disposition: attachment`.

### `POST /api/files/zip?path=plugins/mydir` — Zip a File or Folder

Creates `mydir.zip` in the same parent directory.

```json
{"ok": true, "zipFile": "mydir.zip"}
```

### `POST /api/files/unzip?path=mydir.zip` — Unzip

Expands the archive with `java.util.zip` inside the server's own JVM — no `unzip`
binary on the host, so it works on Windows containers and minimal images.

| Param   | Required | Meaning                                                               |
|---------|----------|-----------------------------------------------------------------------|
| `path`  | yes      | The archive, relative to `files.root-directory`                       |
| `dest`  | no       | Where the members land. Default: a new folder named after the archive  |
| `strip` | no       | Name of a single wrapper folder to lift up, for archives that ship everything inside one top-level directory |

```json
{"ok": true, "files": 128, "written": 481920, "extractedTo": "/srv/mc/world/datapacks/trek"}
```

Entries that would escape the destination are refused, `__MACOSX/` and
`.DS_Store` are skipped, and `dest` may not leave `files.root-directory`.

```json
{"error": "Zip entry escapes destination: ../evil.txt"}
```

The dashboard uses this for data-pack installs: one `POST /api/files/upload`
carries the whole pack and one `POST /api/files/unzip` expands it, so a pack
with 20,000 members still costs two requests.

### `DELETE /api/files?path=old-file.txt` — Delete File or Folder

```json
{"ok": true, "path": "old-file.txt"}
```

### `POST /api/files/move?from=a.txt&to=b.txt` — Rename / Move

```json
{"ok": true}
```

### `POST /api/files/copy?from=src.txt&to=dest.txt` — Copy

```json
{"ok": true}
```

---

### `GET /api/map?world=world&cx=0&cz=0&radius=48&step=2` — Map Colors

Returns a grid of hex color codes for surface blocks (lightweight, not BlueMap/Dynmap).

| Param | Default | Max | Description |
|-------|---------|-----|-------------|
| `world` | `world` | — | World name |
| `cx` | `0` | — | Center X |
| `cz` | `0` | — | Center Z |
| `radius` | `48` | `80` | Grid radius in blocks |
| `step` | `2` | — | Sample every N blocks |

```json
{
  "world": "world",
  "environment": "NORMAL",
  "cx": 0, "cz": 0, "radius": 48, "step": 2,
  "rows": ["4a7c3f,4a7c3f,8a8a8a,...", "4a7c3f,2f5c8f,8a8a8a,...", ...]
}
```

Each row is a comma-separated hex color string. Colors map to Minecraft materials (grass=green, sand=tan, water=blue, stone=gray, etc.).

**Performance warning:** Loading unloaded chunks is synchronous. Don't poll this endpoint continuously.

---

### `POST /api/moderation/tempban` — Temporary Ban

```json
{"player": "Griefer", "minutes": 60, "reason": "Griefing"}
```

Kicks the player immediately if online, applies a ban with expiry.

```json
{"ok": true, "player": "Griefer", "minutes": 60}
```

For permanent ban, kick, ban-ip, gamemode changes, etc. use `POST /api/console` with the appropriate vanilla command (e.g. `ban`, `kick`, `ban-ip`, `gamemode`).

---

## Common Mistakes

1. **401 on every request** — token not changed from default. Edit `plugins/SigmaRCON/config.yml`.
2. **"Connection refused" on port 6031** — plugin didn't start. Check server console for errors.
3. **404 on root `/`** — port is occupied by something else, or firewall blocks it.
4. **Dashboard shows "NetworkError"** — the dashboard is HTTPS, the plugin is HTTP. The Cloudflare Worker (`site/_worker.js`) must be deployed to relay traffic (same-origin). This is the standard setup for sigma-host.
5. **SSE stream empty** — the plugin only sends lines from the server log. If nothing is happening on the server, the stream is silent (but keep-alive comments still arrive every 15 seconds).

---

## Example: curl

```bash
# Health check (no auth)
curl http://localhost:6031/api/health

# Get online players
curl -H "Authorization: Bearer MY_SECRET_TOKEN" \
     http://localhost:6031/api/players

# Run a command
curl -X POST \
     -H "Authorization: Bearer MY_SECRET_TOKEN" \
     -H "Content-Type: application/json" \
     -d '{"command":"say Hello from API"}' \
     http://localhost:6031/api/console

# Read a file
curl -H "Authorization: Bearer MY_SECRET_TOKEN" \
     "http://localhost:6031/api/files?path=server.properties"

# Upload a file
curl -X POST \
     -H "Authorization: Bearer MY_SECRET_TOKEN" \
     --data-binary @myfile.jar \
     "http://localhost:6031/api/files/upload?path=plugins/myfile.jar"

# Get recent console lines
curl -H "Authorization: Bearer MY_SECRET_TOKEN" \
     "http://localhost:6031/api/log?lines=50"
```

---

## Example: JavaScript (fetch)

```javascript
const API = 'http://YOUR_SERVER_IP:6031';
const TOKEN = 'YOUR_API_TOKEN';

// Health check
const health = await fetch(`${API}/api/health`);
console.log(await health.json()); // {"status":"ok"}

// Get players
const players = await fetch(`${API}/api/players`, {
  headers: { 'Authorization': `Bearer ${TOKEN}` }
});
const data = await players.json();
console.log(data.players); // [{name: "Steve", ...}]

// Run command
await fetch(`${API}/api/console`, {
  method: 'POST',
  headers: {
    'Authorization': `Bearer ${TOKEN}`,
    'Content-Type': 'application/json'
  },
  body: JSON.stringify({ command: 'list' })
});

// SSE console stream
const stream = await fetch(`${API}/api/console/stream`, {
  headers: { 'Authorization': `Bearer ${TOKEN}` }
});
const reader = stream.body.getReader();
const decoder = new TextDecoder();
while (true) {
  const { value, done } = await reader.read();
  if (done) break;
  const text = decoder.decode(value, { stream: true });
  // Parse SSE: lines starting with "data: " contain log lines or JSON chat events
  text.split('\n\n').forEach(block => {
    if (block.startsWith('data: ')) {
      const payload = block.slice(6);
      console.log(payload);
    }
  });
}
```

## Automation (plugin 1.3.0)

Config lives in `plugins/SigmaRCON/automation.yml`; jobs in `schedules.yml`.

| Method | Path | What it does |
|---|---|---|
| GET | `/api/automation` | Status: keep-awake bot, freeze-time, schedules, online players |
| POST | `/api/automation/config` | `{"keepalive":{enabled,host,port,minutes,stay,name,maxInRow,mode,stayMinutes,holdMax,windows},"freeze":{enabled,weather,worlds}}` (send only what changes) |
| POST | `/api/automation/schedules` | Add/replace a job: `{id?,name,type:interval|daily|once|startup,every(sec),at:"HH:mm",date:"yyyy-MM-ddTHH:mm",condition:always|empty|players,commands:[..],enabled}` |
| DELETE | `/api/automation/schedules?id=` | Delete a job |
| POST | `/api/automation/schedules/run?id=` | Run a job now |
| POST | `/api/automation/schedules/enable?id=&value=true|false` | Enable/disable |
| POST | `/api/automation/keepalive/test` | Send the bot now, returns the stage it reached |

In-game / console: `/sigma keepalive on|off|now|status|set <minutes>|address <host[:port]>|mode <visit|stay|off>`, `/sigma freeze on|off|status`, `/sigma schedule list|add every <5m> <cmd>|add daily <HH:mm> <cmd>|run|remove|enable|disable <id>` (permission `sigmarcon.admin`).

The keep-awake bot is a real Minecraft client (handshake, login, configuration, play) that joins your public address, stays a few seconds and leaves. The timer restarts whenever a real player joins or leaves. Time/weather freezing only applies while no real player is online.

### Bot name and actions (1.3.0)
The keep-awake bot is named `Sigma_Bot` by default (`keepalive.bot-name`; send `name` in `/api/automation/config`). It is hidden from `/api/players` and last-seen. `keepalive.actions` (`say`, `commands` with `%bot%`, `delay`, `breakEnabled/breakWorld/breakX/breakY/breakZ`) run on the bot's player a moment after it joins, before it leaves.

**Modes and time windows.** `mode` is what applies outside every window: `visit` (short visit, the original behaviour), `stay` (the bot joins after `stayMinutes` quiet minutes, default 1, and STAYS until a real player joins, then leaves at once; it comes back the same number of quiet minutes after the last player left) or `off`. `holdMax` (minutes, default 360) is a safety limit for one stay. `windows` replaces the whole list: `[{"days":["mon",...],"from":"00:00","to":"08:00","mode":"stay","minutes":0}]`. The first window that matches the server's local time (`timezone` in `automation.yml`) wins; `to` earlier than `from` runs past midnight (days are the days it starts on); `from` equal to `to` is the whole day; `minutes` 0 = the normal number for that mode. At most 20 windows. `GET /api/automation` returns `keepalive.mode/stayMinutes/holdMax/windows`, `keepalive.effective` (`mode`, `minutes`, `window` = index or -1 for the default), `keepalive.holding`, `keepalive.inGame`, `keepalive.holdingSince` and `keepalive.holdBlockedSeconds` (the bot waits after a failed stay).

A staying bot answers the server's Keep Alive packets, so it needs the packet ids of the server's Minecraft version (built in for 1.20.2 - 26.1). On a newer version `stay` refuses with a clear message and `visit` keeps working. A staying bot makes the host see a player at all times and keeps the chunks around it loaded: check that your host allows it.

## Activity report (plugin 1.3.0)

The plugin records sessions, server uptime and the bot's last 20 visits in `plugins/SigmaRCON/stats.jsonl` (90 days kept).

| Method | Path | What it does |
|---|---|---|
| GET | `/api/stats?days=30` | `{now, from, sessions:[{n,u,in,out,b}], uptime:[[from,to]], visits:[...]}` |
| DELETE | `/api/stats?olderThanDays=N` or `?all=1` | Delete old records |

The dashboard copies the report to the account (`/api/u/<user>/servers/<id>/stats`, KV key `scache:<email>:<server>`) so charts still work when the server is off. That copy is deleted with the server, with the account, or from the report's footer.
