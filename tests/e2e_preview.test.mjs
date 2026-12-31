import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';

const PORT = 18788;
const BASE = `http://127.0.0.1:${PORT}`;
const PASSWORD = 'preview-e2e-password';

async function waitForReady(timeoutMs = 10000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const r = await fetch(`${BASE}/`);
      if (r.status === 200) return;
    } catch {
      // Retry.
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  throw new Error('Preview server did not start in time');
}

test('full E2E preview lifecycle: assets, auth, overview, sleep/wake, Bedrock player, chunks, logs', async (t) => {
  const proc = spawn(process.execPath, ['scripts/dev_preview.mjs'], {
    env: {
      ...process.env,
      PREVIEW_PORT: String(PORT),
      PREVIEW_PASSWORD: PASSWORD,
      PREVIEW_INITIAL_STATE: 'running',
      PREVIEW_WAKE_DELAY_MS: '250',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  t.after(() => {
    proc.kill('SIGTERM');
  });

  await waitForReady();

  // Static assets
  for (const asset of ['/', '/styles.css', '/app.js']) {
    const res = await fetch(`${BASE}${asset}`);
    assert.equal(res.status, 200, `${asset} should return 200`);
  }

  // Unauthenticated blocked
  const unauth = await fetch(`${BASE}/api/overview`);
  assert.equal(unauth.status, 401);

  // Login with Host/Origin set to localhost:<PORT> (matches browser visiting http://localhost:<PORT>)
  const httpMod = await import('node:http');
  const localhostLoginStatus = await new Promise((resolve, reject) => {
    const req = httpMod.request({
      host: '127.0.0.1',
      port: PORT,
      path: '/api/login',
      method: 'POST',
      headers: {
        Host: `localhost:${PORT}`,
        Origin: `http://localhost:${PORT}`,
        'Content-Type': 'application/json',
      },
    }, (res) => {
      res.resume();
      res.on('end', () => resolve(res.statusCode));
    });
    req.on('error', reject);
    req.end(JSON.stringify({ password: PASSWORD }));
  });
  assert.equal(localhostLoginStatus, 200, 'login from http://localhost:<PORT> must not hit CSRF 403');

  // Password-only login
  const loginRes = await fetch(`${BASE}/api/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Origin: BASE },
    body: JSON.stringify({ password: PASSWORD }),
  });
  assert.equal(loginRes.status, 200);
  const cookie = (loginRes.headers.get('set-cookie') || '').split(';')[0];
  assert.ok(cookie.startsWith('blockpanel_session='));

  const api = async (path, method = 'GET', body = undefined) => {
    const headers = { Cookie: cookie };
    if (method !== 'GET') headers.Origin = BASE;
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const r = await fetch(`${BASE}${path}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    return { status: r.status, data: await r.json() };
  };

  // Initial running overview
  const ov = await api('/api/overview');
  assert.equal(ov.status, 200);
  assert.equal(ov.data.bootPhase, 'online');
  assert.equal(ov.data.bedrockPort, 19132);
  assert.equal(ov.data.agent.paper.geyser, true);
  assert.equal(ov.data.agent.paper.floodgate, true);

  // Add a Bedrock player (.PhoneFriend) and verify whitelist toggle + per-player add
  const addRes = await api('/api/add', 'POST', { name: '.PhoneFriend', role: 'Игрок', whitelist: false });
  assert.equal(addRes.status, 200);
  const players = await api('/api/players');
  assert.equal(players.status, 200);
  const bedrockPlayer = players.data.players.find((p) => p.name === '.PhoneFriend');
  assert.ok(bedrockPlayer && bedrockPlayer.bedrock === true && bedrockPlayer.whitelisted === false);

  const wlAddRes = await api('/api/whitelist/player', 'POST', { name: '.PhoneFriend', uuid: bedrockPlayer.id, whitelisted: true });
  assert.equal(wlAddRes.status, 200);
  assert.equal(wlAddRes.data.whitelisted, true);

  const wlToggleOff = await api('/api/whitelist/toggle', 'POST', { enabled: false });
  assert.equal(wlToggleOff.status, 200);
  assert.equal(wlToggleOff.data.enabled, false);
  const wlToggleOn = await api('/api/whitelist/toggle', 'POST', { enabled: true });
  assert.equal(wlToggleOn.status, 200);
  assert.equal(wlToggleOn.data.enabled, true);

  // Update chunks
  const chunkRes = await api('/api/settings/chunks', 'POST', { viewDistance: 9, simulationDistance: 5 });
  assert.equal(chunkRes.status, 200);
  assert.equal(chunkRes.data.viewDistance, 9);

  // Logs filter
  const logs = await api('/api/logs?lines=50&level=warn');
  assert.equal(logs.status, 200);
  assert.ok(logs.data.lines.length >= 1);

  // Streaming FormData .jar upload -> pending list -> delete (exercises Transfer-Encoding: chunked)
  const pyZip = await import('node:child_process');
  const validZipBase64 = pyZip.execFileSync('python3', [
    '-c',
    'import io, zipfile, base64; b=io.BytesIO(); z=zipfile.ZipFile(b,"w"); z.writestr("plugin.yml","name: WorldGuard\\nversion: 1.0\\n"); z.close(); print(base64.b64encode(b.getvalue()).decode())',
  ]).toString('utf-8').trim();
  const validZipBytes = Buffer.from(validZipBase64, 'base64');
  const fd = new FormData();
  fd.append('file', new Blob([validZipBytes], { type: 'application/java-archive' }), 'WorldGuard.jar');
  const uploadResp = await fetch(`${BASE}/api/plugins/upload`, {
    method: 'POST',
    headers: { Cookie: cookie, Origin: BASE },
    body: fd,
  });
  assert.equal(uploadResp.status, 201, `Expected 201 from streaming upload, got ${uploadResp.status}`);
  const pluginsList = await api('/api/plugins');
  assert.equal(pluginsList.status, 200);
  assert.ok(pluginsList.data.pending.some((p) => p.name === 'WorldGuard.jar'));
  const delRes = await api('/api/plugins/WorldGuard.jar', 'DELETE');
  assert.equal(delRes.status, 200);

  // Sleep -> stopped -> wake -> online
  const sleepRes = await api('/api/server/sleep', 'POST', {});
  assert.equal(sleepRes.status, 202);
  let asleep = false;
  for (let i = 0; i < 20; i++) {
    const check = await api('/api/overview');
    if (check.data.bootPhase === 'sleeping') {
      asleep = true;
      break;
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  assert.equal(asleep, true, 'server should transition to sleeping');

  const wakeRes = await api('/api/server/wake', 'POST', {});
  assert.equal(wakeRes.status, 200);
  let awake = false;
  for (let i = 0; i < 25; i++) {
    const check = await api('/api/overview');
    if (check.data.bootPhase === 'online') {
      awake = true;
      break;
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  assert.equal(awake, true, 'server should wake back to online');

  proc.kill('SIGTERM');
  await once(proc, 'exit');
});
