// Local dev server for the SigmaRCON dashboard.
//
// Runs the real site/_worker.js (plugin / rcon / panel / ftp / discover relays
// + static assets) on plain Node, and routes /api/auth/* to the real Pages
// Functions modules in site/functions, backed by an in-memory KV.
//
// This is a convenience harness for clicking around the site locally — it is
// NOT a full workerd emulator. cloudflare:sockets is stubbed, so RCON / FTP /
// panel-WebSocket relays will report an error if actually used (use
// `wrangler pages dev` for those).
//
//   node tools/devserver/devserver.mjs            # http://localhost:8787
//   PORT=9000 node tools/devserver/devserver.mjs
import { createServer } from 'node:http';
import { readFile, stat } from 'node:fs/promises';
import { extname, join, normalize, resolve, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { register } from 'node:module';

const __dirname = fileURLToPath(new URL('.', import.meta.url));
const SITE = resolve(__dirname, '..', '..', 'site');
const PORT = parseInt(process.env.PORT || '8787', 10);

// Map `cloudflare:sockets` -> local stub before importing any site code.
register(pathToFileURL(join(__dirname, 'loader.mjs')).href);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.ico': 'image/x-icon',
  '.zip': 'application/zip',
  '.txt': 'text/plain; charset=utf-8',
  '.map': 'application/json; charset=utf-8',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
};

// ---- static assets (stands in for env.ASSETS) ----------------------------
async function serveAsset(request) {
  const url = new URL(request.url);
  let pathname = decodeURIComponent(url.pathname);
  if (pathname === '/' || pathname === '') pathname = '/index.html';

  const target = normalize(join(SITE, pathname));
  if (target !== SITE && !target.startsWith(SITE + sep)) {
    return new Response('Forbidden', { status: 403 });
  }
  try {
    let filePath = target;
    const st = await stat(filePath);
    if (st.isDirectory()) filePath = join(filePath, 'index.html');
    const buf = await readFile(filePath);
    const ext = extname(filePath).toLowerCase();
    return new Response(buf, {
      status: 200,
      headers: { 'Content-Type': MIME[ext] || 'application/octet-stream' },
    });
  } catch {
    return new Response('Not found: ' + pathname, {
      status: 404,
      headers: { 'Content-Type': 'text/plain; charset=utf-8' },
    });
  }
}

// ---- in-memory KV (stands in for USERS / SESSIONS / OTP_CODES) ------------
function makeKV(label) {
  const store = new Map();
  return {
    async get(key, type) {
      const rec = store.get(key);
      if (!rec) return null;
      if (rec.exp && Date.now() > rec.exp) { store.delete(key); return null; }
      if (type === 'json') { try { return JSON.parse(rec.value); } catch { return null; } }
      return rec.value;
    },
    async put(key, value, opts = {}) {
      store.set(key, {
        value: String(value),
        exp: opts.expirationTtl ? Date.now() + opts.expirationTtl * 1000 : 0,
      });
    },
    async delete(key) { store.delete(key); },
    async list({ prefix } = {}) {
      const keys = [...store.keys()]
        .filter((k) => !prefix || k.startsWith(prefix))
        .map((name) => ({ name }));
      return { keys, list_complete: true, cursor: '' };
    },
    _label: label,
  };
}

const env = {
  ASSETS: { fetch: serveAsset },
  USERS: makeKV('USERS'),
  SESSIONS: makeKV('SESSIONS'),
  OTP_CODES: makeKV('OTP_CODES'),
  GOOGLE_CLIENT_ID: process.env.GOOGLE_CLIENT_ID || 'local-dev.apps.googleusercontent.com',
  MAIL_FROM_DOMAIN: process.env.MAIL_FROM_DOMAIN || 'example.com',
  MAIL_FROM_ADDRESS: process.env.MAIL_FROM_ADDRESS || 'login@example.com',
  CURSEFORGE_API_KEY: process.env.CURSEFORGE_API_KEY || '',
};

// ---- Pages Functions: /api/auth/* ----------------------------------------
const AUTH_ROUTES = {
  '/api/auth/google': 'functions/api/auth/google.js',
  '/api/auth/login': 'functions/api/auth/login.js',
  '/api/auth/logout': 'functions/api/auth/logout.js',
  '/api/auth/me': 'functions/api/auth/me.js',
  '/api/auth/resend-code': 'functions/api/auth/resend-code.js',
  '/api/auth/signup-verify': 'functions/api/auth/signup-verify.js',
  '/api/auth/signup': 'functions/api/auth/signup.js',
};

const jsonReply = (obj, status) =>
  new Response(JSON.stringify(obj), { status, headers: { 'Content-Type': 'application/json' } });

async function handleAuth(request, pathname) {
  const rel = AUTH_ROUTES[pathname];
  if (!rel) return jsonReply({ error: 'unknown auth route: ' + pathname }, 404);
  const mod = await import(pathToFileURL(join(SITE, rel)).href + '?t=' + Date.now());
  const m = request.method.toLowerCase();
  const fn = mod['onRequest' + m[0].toUpperCase() + m.slice(1)];
  if (!fn) return jsonReply({ error: 'method not allowed' }, 405);
  return fn({ request, params: {}, env, context: {} });
}

// ---- load the real worker -------------------------------------------------
const worker = (await import(pathToFileURL(join(SITE, '_worker.js')).href + '?t=' + Date.now())).default;

function toWebRequest(req, url, bodyBuffer) {
  const headers = new Headers();
  for (const [k, v] of Object.entries(req.headers)) {
    if (['host', 'connection', 'content-length', 'transfer-encoding', 'accept-encoding'].includes(k)) continue;
    if (Array.isArray(v)) v.forEach((x) => headers.append(k, x));
    else if (v != null) headers.append(k, v);
  }
  const hasBody = bodyBuffer && bodyBuffer.length > 0 && req.method !== 'GET' && req.method !== 'HEAD';
  return new Request(url, { method: req.method, headers, body: hasBody ? bodyBuffer : undefined });
}

const server = createServer(async (req, res) => {
  try {
    const host = req.headers.host || '127.0.0.1:' + PORT;
    const url = new URL(req.url, 'http://' + host);

    const chunks = [];
    for await (const c of req) chunks.push(c);
    const request = toWebRequest(req, url, Buffer.concat(chunks));

    let response;
    if (url.pathname.startsWith('/api/auth/')) {
      response = await handleAuth(request, url.pathname);
    } else {
      response = await worker.fetch(request, env, {});
    }

    res.statusCode = response.status;
    const setCookies = typeof response.headers.getSetCookie === 'function' ? response.headers.getSetCookie() : [];
    for (const [k, v] of response.headers) {
      if (k.toLowerCase() === 'set-cookie') continue;
      res.setHeader(k, v);
    }
    if (setCookies.length) res.setHeader('Set-Cookie', setCookies);

    const buf = Buffer.from(await response.arrayBuffer());
    res.end(buf);
  } catch (e) {
    res.statusCode = 500;
    res.setHeader('Content-Type', 'text/plain; charset=utf-8');
    res.end('devserver error: ' + ((e && e.stack) || e));
  }
});

server.listen(PORT, () => {
  console.log('SigmaRCON dev server -> http://localhost:' + PORT + '/');
  console.log('  site dir : ' + SITE);
  console.log('  dashboard: http://localhost:' + PORT + '/dashboard.html');
  console.log('  login    : http://localhost:' + PORT + '/login.html');
});
