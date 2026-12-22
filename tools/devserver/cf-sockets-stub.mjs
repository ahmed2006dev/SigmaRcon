// Stub for Cloudflare's "cloudflare:sockets" module so the Pages/Worker
// code can be imported under plain Node for local dashboard testing.
export function connect() {
  throw new Error(
    'cloudflare:sockets is not available in local dev — the RCON / FTP / panel-WS relays need `wrangler pages dev`.'
  );
}
export default { connect };
