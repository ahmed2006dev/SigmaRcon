#!/usr/bin/env node
/**
 * SigmaRCON API self-test — run against a live plugin instance.
 *
 * Usage:
 *   node api-test.js http://localhost:6031 YOUR_TOKEN
 *
 * If no args, uses defaults (localhost:6031, config.yml token).
 * Exits 0 if all tests pass, 1 if any fail.
 */

const BASE = process.argv[2] || 'http://localhost:6031';
const TOKEN = process.argv[3] || '';
let pass = 0, fail = 0;

function auth() { return { 'Authorization': `Bearer ${TOKEN}` }; }

async function test(name, fn) {
  try {
    await fn();
    pass++;
    console.log(`  PASS  ${name}`);
  } catch (e) {
    fail++;
    console.error(`  FAIL  ${name}: ${e.message}`);
  }
}

function assert(cond, msg) { if (!cond) throw new Error(msg || 'assertion failed'); }

async function get(path) {
  const r = await fetch(`${BASE}${path}`, { headers: auth() });
  const text = await r.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: r.status, headers: r.headers, json, text };
}

async function post(path, body, contentType) {
  const headers = { ...auth() };
  if (contentType) headers['Content-Type'] = contentType;
  const r = await fetch(`${BASE}${path}`, {
    method: 'POST', headers,
    body: typeof body === 'string' ? body : JSON.stringify(body)
  });
  const text = await r.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: r.status, json, text };
}

async function del(path) {
  const r = await fetch(`${BASE}${path}`, { method: 'DELETE', headers: auth() });
  const text = await r.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: r.status, json, text };
}

(async () => {
  console.log(`\nSigmaRCON API Test — ${BASE}\n`);

  // --- Unauthenticated endpoints ---
  await test('GET / (verification page)', async () => {
    const r = await fetch(`${BASE}/`);
    assert(r.status === 200, `status ${r.status}`);
    const html = await r.text();
    assert(html.includes('SigmaRCON'), 'no SigmaRCON in page');
    assert(html.includes('Sigma Host'), 'no Sigma Host in page');
  });

  await test('GET /api/health (no auth)', async () => {
    const r = await fetch(`${BASE}/api/health`);
    assert(r.status === 200, `status ${r.status}`);
    const j = await r.json();
    assert(j.status === 'ok', `status=${j.status}`);
  });

  await test('GET /api/health (with auth)', async () => {
    const r = await fetch(`${BASE}/api/health`, { headers: auth() });
    assert(r.status === 200, `status ${r.status}`);
  });

  // --- Auth required ---
  await test('GET /api/players without auth → 401', async () => {
    const r = await fetch(`${BASE}/api/players`);
    assert(r.status === 401, `status ${r.status}`);
  });

  // --- Players ---
  await test('GET /api/players', async () => {
    const r = await get('/api/players');
    assert(r.status === 200, `status ${r.status}`);
    assert(Array.isArray(r.json.players), 'no players array');
  });

  // --- Commands ---
  await test('GET /api/commands', async () => {
    const r = await get('/api/commands');
    assert(r.status === 200, `status ${r.status}`);
    assert(Array.isArray(r.json.commands), 'no commands array');
    assert(r.json.commands.length > 0, 'commands array empty');
  });

  // --- Console ---
  await test('POST /api/console (say)', async () => {
    const r = await post('/api/console', { command: 'say api-test-ping' });
    assert(r.status === 200 || r.status === 202, `status ${r.status}`);
    assert(r.json.ok === true, `ok=${r.json.ok}`);
  });

  await test('POST /api/console (empty command → 400)', async () => {
    const r = await post('/api/console', { command: '' });
    assert(r.status === 400, `status ${r.status}`);
  });

  await test('POST /api/console (GET → 405)', async () => {
    const r = await get('/api/console');
    assert(r.status === 405, `status ${r.status}`);
  });

  // --- Log ---
  await test('GET /api/log', async () => {
    const r = await get('/api/log');
    assert(r.status === 200, `status ${r.status}`);
    assert(Array.isArray(r.json.lines), 'no lines array');
  });

  await test('GET /api/log?lines=5', async () => {
    const r = await get('/api/log?lines=5');
    assert(r.status === 200, `status ${r.status}`);
    assert(r.json.lines.length <= 5, `got ${r.json.lines.length} lines`);
  });

  // --- Memory ---
  await test('GET /api/memory', async () => {
    const r = await get('/api/memory');
    assert(r.status === 200, `status ${r.status}`);
    assert(typeof r.json.usedMb === 'number', 'no usedMb');
    assert(typeof r.json.maxMb === 'number', 'no maxMb');
  });

  // --- Chunks ---
  await test('GET /api/chunks', async () => {
    const r = await get('/api/chunks');
    assert(r.status === 200, `status ${r.status}`);
    assert(typeof r.json.tps === 'number', 'no tps');
  });

  // --- Last Seen ---
  await test('GET /api/lastseen', async () => {
    const r = await get('/api/lastseen');
    assert(r.status === 200, `status ${r.status}`);
    assert(typeof r.json.players === 'object', 'no players object');
  });

  // --- Inventory ---
  const onlinePlayers = (await (await fetch(`${BASE}/api/players`, { headers: auth() })).json()).players;
  if (onlinePlayers.length > 0) {
    const pname = onlinePlayers[0].name;
    await test(`GET /api/inventory?player=${pname}`, async () => {
      const r = await get(`/api/inventory?player=${encodeURIComponent(pname)}`);
      assert(r.status === 200, `status ${r.status}`);
      assert(Array.isArray(r.json.main), 'no main array');
      assert(Array.isArray(r.json.armor), 'no armor array');
    });
  } else {
    await test('GET /api/inventory (skipped — no players online)', async () => {});
  }

  await test('GET /api/inventory?player=NonExistent → 404', async () => {
    const r = await get('/api/inventory?player=ZZZZZZZ_FAKE_999');
    assert(r.status === 404, `status ${r.status}`);
  });

  // --- Files ---
  await test('GET /api/files (list root directory)', async () => {
    const r = await get('/api/files');
    assert(r.status === 200, `status ${r.status}`);
    assert(r.json.type === 'directory', `type=${r.json.type}`);
    assert(Array.isArray(r.json.entries), 'no entries array');
  });

  await test('POST /api/files/create (temp file)', async () => {
    const r = await post('/api/files/create?path=__sigmarcon_test.txt&type=file');
    assert(r.status === 200, `status ${r.status}`);
    assert(r.json.ok === true, 'not ok');
  });

  await test('POST /api/files (write temp file)', async () => {
    const r = await post('/api/files?path=__sigmarcon_test.txt', 'hello from test');
    assert(r.status === 200, `status ${r.status}`);
    assert(r.json.bytesWritten === 15, `bytes=${r.json.bytesWritten}`);
  });

  await test('GET /api/files (read temp file)', async () => {
    const r = await get('/api/files?path=__sigmarcon_test.txt');
    assert(r.status === 200, `status ${r.status}`);
    assert(r.json.content === 'hello from test', `content=${r.json.content}`);
  });

  await test('DELETE /api/files (remove temp file)', async () => {
    const r = await del('/api/files?path=__sigmarcon_test.txt');
    assert(r.status === 200, `status ${r.status}`);
  });

  await test('GET /api/files?path=NONEXISTENT → 404', async () => {
    const r = await get('/api/files?path=__nonexistent_99999.txt');
    assert(r.status === 404, `status ${r.status}`);
  });

  // --- Map ---
  await test('GET /api/map (default)', async () => {
    const r = await get('/api/map');
    assert(r.status === 200, `status ${r.status}`);
    assert(Array.isArray(r.json.rows), 'no rows array');
    assert(r.json.rows.length > 0, 'rows empty');
  });

  // --- SSE stream (quick check — open, read one frame, abort) ---
  await test('GET /api/console/stream (SSE, read first chunk)', async () => {
    const ac = new AbortController();
    const timer = setTimeout(() => ac.abort(), 3000);
    const r = await fetch(`${BASE}/api/console/stream`, {
      headers: auth(), signal: ac.signal
    });
    assert(r.status === 200, `status ${r.status}`);
    assert(r.headers.get('Content-Type')?.includes('text/event-stream'),
      `content-type=${r.headers.get('Content-Type')}`);
    // Read up to 1KB or 3s
    const reader = r.body.getReader();
    const { value } = await Promise.race([
      reader.read(),
      new Promise(resolve => setTimeout(() => resolve({ value: undefined }), 3000))
    ]);
    clearTimeout(timer);
    ac.abort();
    if (value) {
      const text = new TextDecoder().decode(value);
      assert(text.length > 0, 'empty stream');
    }
  });

  // --- Moderation ---
  await test('POST /api/moderation/tempban (wrong path → 404)', async () => {
    const r = await post('/api/moderation/wrong', { player: 'X' });
    assert(r.status === 404, `status ${r.status}`);
  });

  await test('POST /api/moderation/tempban (no player → 400)', async () => {
    const r = await post('/api/moderation/tempban', { minutes: 1 });
    assert(r.status === 400, `status ${r.status}`);
  });

  // --- Summary ---
  console.log(`\n${pass} passed, ${fail} failed\n`);
  process.exit(fail > 0 ? 1 : 0);
})();
