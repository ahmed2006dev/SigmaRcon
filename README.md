# SigmaRCON

HTTP API bridge for Paper Minecraft servers, built for sigma-host dashboards
(Cloudflare Pages/Workers or anything else that can call an HTTPS/HTTP API).

## Setup

1. Build via the included GitHub Actions workflow (push to `main`, or run it
   manually from the Actions tab) — grab `SigmaRCON.jar` from the workflow's
   artifacts.
2. Drop the jar in your server's `plugins/` folder and start the server once
   so it generates `plugins/SigmaRCON/config.yml`.
3. Edit `config.yml`:
   - Set `security.api-token` to a long random string.
   - Set `security.allowed-origins` to your site's origin
     (e.g. `https://yoursite.pages.dev`).
4. Restart the server.
5. From your Worker, call the API with the header:
   `Authorization: Bearer <your-api-token>`

## Endpoints

All endpoints below require the `Authorization: Bearer <token>` header
except `/api/health`.

| Method | Path                    | Purpose                                              |
|--------|-------------------------|-------------------------------------------------------|
| GET    | `/api/health`           | Unauthenticated reachability check                     |
| GET    | `/api/files?path=`      | List a directory, or read a file's content             |
| POST   | `/api/files?path=`      | Overwrite a file (raw body = new content)               |
| DELETE | `/api/files?path=`      | Delete a file or folder (recursive)                     |
| POST   | `/api/files/create?path=&type=file\|directory` | Create a new file or folder         |
| POST   | `/api/files/upload?path=` | Upload raw bytes to a file                            |
| GET    | `/api/files/download?path=` | Download a file                                     |
| POST   | `/api/files/zip?path=`  | Zip a file or folder in place                           |
| POST   | `/api/console`          | Body `{"command":"say hi"}` — run a console command     |
| GET    | `/api/console/stream`   | Server-Sent Events: live console log + chunk-lag alerts |
| GET    | `/api/players`          | Online players with live x/y/z/world                    |
| GET    | `/api/lastseen`         | Last known location per player, online or not            |
| GET    | `/api/chunks`           | Current TPS + any chunks flagged as high-load             |
| GET    | `/api/memory`           | JVM heap usage (MB)                                        |
| GET    | `/api/inventory?player=` | Player inventory (main 36 + armor 36-39 + offhand)         |
| POST   | `/api/inventory/clear-slot?player=&slot=` | Clear one item slot                              |
| POST   | `/api/inventory/give?player=&item=&count=` | Give an item by Material name                    |
| GET    | `/api/map?world=&cx=&cz=&radius=&step=` | Top-down terrain color grid                      |
| POST   | `/api/files/move?from=&to=` | Move a file or folder                                     |
| POST   | `/api/files/copy?from=&to=` | Copy a file or folder (recursive)                         |
| POST   | `/api/files/unzip?path=&dest=&strip=` | Expand a `.zip` (zip-slip protected). `dest` = target folder, `strip` = lift one wrapper folder |
| POST   | `/api/moderation/tempban` | Body `{"player","minutes","reason"}` — ban then pardon    |

All file paths are relative to the server's working directory
(`files.root-directory` in config.yml) and are sandboxed by `PathSecurity` —
`../` traversal and symlink escapes are blocked.

## Site — Cloudflare Pages deployment

The `site/` folder is a Cloudflare Pages project (static pages + Functions).
Deploy it by pointing Pages at this repo with **build output directory = `site`**
(or `wrangler pages deploy site` for a direct upload). Functions are picked up
automatically from `site/functions`.

Required bindings (Pages → Settings → Functions → KV namespace bindings / variables):

| Type | Name | Notes |
|------|------|-------|
| KV namespace | `USERS` | `user:<email>` account records |
| KV namespace | `SESSIONS` | `session:<token>` login sessions, 30-day TTL |
| KV namespace | `OTP_CODES` | `otp:signup:<email>` verification codes, 10-min TTL |
| Environment variable | `GOOGLE_CLIENT_ID` | must match the client ID in `login.html`/`signup.html` |
| Environment variable | `MAIL_FROM_DOMAIN` | your verified domain for MailChannels (see `_mailer.js`) |
| Environment variable | `MAIL_FROM_ADDRESS` | optional; defaults to `login@<MAIL_FROM_DOMAIN>` |

Note: `signup.js` currently auto-verifies accounts (no email step) until a
verified domain + MailChannels DNS lockdown record exists. The OTP flow
(`signup-verify.js`, `resend-code.js`) is already built and just needs the
auto-verify removed from `signup.js` once email sending works.

The **RCON relay** uses Cloudflare's `cloudflare:sockets` TCP API, which
is available on all Workers plans (no paid plan required). Two things gate
it — and the deployment method decides which works:

- **Drag-and-drop on the dashboard?** It does NOT compile a `functions/`
  directory, so `/api/rcon/*` replies 405/empty. The project includes a
  root **`site/_worker.js`** that hosts the RCON relay for exactly this
  case — just make sure it is in the uploaded folder's root (drag the
  whole `site` folder) and redeploy. When you deploy with Wrangler or the
  Git integration, `_worker.js` is ignored and `functions/api/rcon/*` is
  used instead.
- **The RCON port must be publicly reachable** from Cloudflare's network.
  Browsers can't open raw TCP sockets, so the relay connects *from
  Cloudflare* to `host:25575` — port-forward TCP 25575 on home servers,
  else the dashboard reports "could not open TCP connection".

The plugin's own `/api/*` endpoints need none of this.

Then set `security.allowed-origins` in the server's `config.yml` to your
deployed Pages URL (e.g. `https://yoursite.pages.dev`), restart the server,
and the dashboard talks to it directly over HTTPS on `server.port` (6031).

## Notes / honest limitations

- **Chunk lag detection is a heuristic, not real profiling.** Paper's public
  API doesn't expose true per-chunk MSPT. `ChunkLagMonitor` scores each
  loaded chunk by `entities + tileEntities*2` and flags anything over your
  configured threshold. For precise per-chunk timing, pair this with Spark
  (as discussed) — SigmaRCON's chunk data is a fast, dependency-free proxy,
  good enough to catch "something is very wrong over here" but not exact.
- **Live console is Server-Sent Events, not a raw WebSocket** — the JDK's
  built-in `com.sun.net.httpserver` has no WebSocket support, and SSE avoids
  pulling in an extra dependency. A `fetch()` stream reader or `EventSource`
  on the Worker/frontend side both work with it directly.
- **Console command execution and player lookups always hop onto the main
  server thread** via `Bukkit.getScheduler().runTask(...)`, since Bukkit API
  calls aren't thread-safe from the HTTP server's own thread pool.
