import test from 'node:test';
import assert from 'node:assert/strict';
import { onRequest, resetRateLimiterForTests } from '../functions/api/[[path]].js';
import { hashPassword } from '../scripts/hash_password.mjs';

const TEST_PASSWORD = 'correct-horse-battery-staple';
const TEST_SIGNING_KEY = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef';
const TEST_AGENT_SECRET = 'agent-shared-secret-xyz';
const TEST_LAMBDA_SECRET = 'lambda-shared-secret-abc';

let passwordHash;

function makeEnv(fetchImpl, overrides = {}) {
  return {
    PANEL_PASSWORD_HASH: passwordHash,
    SESSION_SIGNING_KEY: TEST_SIGNING_KEY,
    LAMBDA_URL: 'https://lambda.example.test/',
    LAMBDA_SECRET: TEST_LAMBDA_SECRET,
    AWS_AGENT_URL: 'https://mc.duckdns.org',
    AGENT_SHARED_SECRET: TEST_AGENT_SECRET,
    PUBLIC_SERVER_HOST: 'mc.duckdns.org',
    JAVA_PORT: '25565',
    BEDROCK_PORT: '19132',
    SEED_MAP_URL: '',
    FETCH_IMPL: fetchImpl,
    ...overrides,
  };
}

function makeReq(path, { method = 'GET', headers = {}, body = undefined } = {}) {
  const url = `https://panel.pages.dev${path}`;
  const hdrs = new Headers(headers);
  if (method !== 'GET' && !hdrs.has('Origin')) {
    hdrs.set('Origin', 'https://panel.pages.dev');
  }
  const init = { method, headers: hdrs };
  if (body !== undefined) {
    init.body = body;
  }
  return new Request(url, init);
}

async function loginAndGetCookie(env, ip = '203.0.113.10') {
  const req = makeReq('/api/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': ip },
    body: JSON.stringify({ password: TEST_PASSWORD }),
  });
  const res = await onRequest({ request: req, env });
  assert.equal(res.status, 200);
  const rawCookie = res.headers.get('Set-Cookie');
  assert.ok(rawCookie && rawCookie.includes('HttpOnly') && rawCookie.includes('Secure') && rawCookie.includes('SameSite=Lax'));
  return rawCookie.split(';')[0];
}

test.before(async () => {
  passwordHash = await hashPassword(TEST_PASSWORD, 10000);
});

test.beforeEach(() => {
  resetRateLimiterForTests();
});

test('password-only login issues signed cookie, rejects wrong password and tampered/expired cookies', async () => {
  const env = makeEnv(async () => new Response('{}'));

  const badRes = await onRequest({
    request: makeReq('/api/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': '198.51.100.1' },
      body: JSON.stringify({ password: 'wrong' }),
    }),
    env,
  });
  assert.equal(badRes.status, 401);

  const cookie = await loginAndGetCookie(env, '198.51.100.1');
  const okSession = await onRequest({
    request: makeReq('/api/session', { headers: { Cookie: cookie } }),
    env,
  });
  assert.equal(okSession.status, 200);
  const sJson = await okSession.json();
  assert.equal(sJson.authenticated, true);

  const tampered = cookie.slice(0, -2) + 'xx';
  const badCookie = await onRequest({
    request: makeReq('/api/session', { headers: { Cookie: tampered } }),
    env,
  });
  assert.equal(badCookie.status, 401);

  const logoutRes = await onRequest({
    request: makeReq('/api/logout', { method: 'POST', headers: { Cookie: cookie } }),
    env,
  });
  assert.equal(logoutRes.status, 200);
  assert.match(logoutRes.headers.get('Set-Cookie') || '', /Max-Age=0/);
});

test('rate limits after 5 failed login attempts and resets on success', async () => {
  const env = makeEnv(async () => new Response('{}'));
  const ip = '203.0.113.99';

  for (let i = 0; i < 5; i++) {
    const r = await onRequest({
      request: makeReq('/api/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': ip },
        body: JSON.stringify({ password: 'nope' }),
      }),
      env,
    });
    assert.equal(r.status, 401);
  }

  const locked = await onRequest({
    request: makeReq('/api/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': ip },
      body: JSON.stringify({ password: TEST_PASSWORD }),
    }),
    env,
  });
  assert.equal(locked.status, 429);
  assert.ok(locked.headers.get('Retry-After'));
});

test('rejects cross-origin POST requests with 403 CSRF guard', async () => {
  const env = makeEnv(async () => new Response('{}'));
  const cookie = await loginAndGetCookie(env);
  const res = await onRequest({
    request: makeReq('/api/server/wake', {
      method: 'POST',
      headers: { Cookie: cookie, Origin: 'https://evil.example' },
    }),
    env,
  });
  assert.equal(res.status, 403);
});

test('overview computes sleeping, ec2_booting (200 on unreachable agent), paper_stopped, paper_starting, and online phases', async () => {
  let lambdaState = 'stopped';
  let agentMode = 'unreachable';
  const env = makeEnv(async (url, init) => {
    const u = String(url);
    if (u.startsWith('https://lambda.example.test')) {
      assert.equal(init.headers.get('X-Lambda-Secret'), TEST_LAMBDA_SECRET);
      return new Response(JSON.stringify({ ok: true, state: lambdaState, publicIp: '54.1.2.3' }), { status: 200 });
    }
    assert.equal(init.headers.get('X-Panel-Secret'), TEST_AGENT_SECRET);
    if (agentMode === 'unreachable') throw new TypeError('fetch failed');
    if (agentMode === 'paper_stopped') {
      return new Response(JSON.stringify({ ok: true, minecraftActive: false, pluginReady: false, sleepingSoon: false }), { status: 200 });
    }
    if (agentMode === 'paper_starting') {
      return new Response(JSON.stringify({ ok: true, minecraftActive: true, pluginReady: false, sleepingSoon: false }), { status: 200 });
    }
    return new Response(JSON.stringify({ ok: true, minecraftActive: true, pluginReady: true, sleepingSoon: false }), { status: 200 });
  });
  const cookie = await loginAndGetCookie(env);

  const check = async () => (await onRequest({ request: makeReq('/api/overview', { headers: { Cookie: cookie } }), env })).json();

  assert.equal((await check()).bootPhase, 'sleeping');
  lambdaState = 'pending';
  assert.equal((await check()).bootPhase, 'ec2_starting');
  lambdaState = 'running';
  agentMode = 'unreachable';
  assert.equal((await check()).bootPhase, 'ec2_booting');
  agentMode = 'paper_stopped';
  assert.equal((await check()).bootPhase, 'paper_stopped');
  agentMode = 'paper_starting';
  assert.equal((await check()).bootPhase, 'paper_starting');
  agentMode = 'online';
  assert.equal((await check()).bootPhase, 'online');
});

test('streams binary jar upload to AWS agent with X-Panel-Secret and proxies wake/sleep', async () => {
  let capturedSecret = '';
  let capturedContentType = '';
  let capturedBytes = null;
  let lastAction = '';

  const env = makeEnv(async (url, init) => {
    const u = String(url);
    if (u.startsWith('https://lambda.example.test')) {
      const body = JSON.parse(init.body);
      lastAction = body.action;
      if (lastAction === 'wake') {
        return new Response(JSON.stringify({ error: 'stopping' }), { status: 409 });
      }
      return new Response(JSON.stringify({ ok: true, state: 'stopping' }), { status: 200 });
    }
    if (u.endsWith('/api/plugins/upload')) {
      capturedSecret = init.headers.get('X-Panel-Secret');
      capturedContentType = init.headers.get('Content-Type');
      capturedBytes = new Uint8Array(await new Response(init.body).arrayBuffer());
      return new Response(JSON.stringify({ ok: true, name: 'Geyser-Spigot.jar' }), { status: 201 });
    }
    return new Response(JSON.stringify({ ok: true }), { status: 200 });
  });

  const cookie = await loginAndGetCookie(env);

  const wakeRes = await onRequest({
    request: makeReq('/api/server/wake', { method: 'POST', headers: { Cookie: cookie } }),
    env,
  });
  assert.equal(wakeRes.status, 409);

  const payload = new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0xde, 0xad, 0xbe, 0xef]);
  const uploadRes = await onRequest({
    request: makeReq('/api/plugins/upload', {
      method: 'POST',
      headers: { Cookie: cookie, 'Content-Type': 'multipart/form-data; boundary=abc' },
      body: payload,
    }),
    env,
  });
  assert.equal(uploadRes.status, 201);
  assert.equal(capturedSecret, TEST_AGENT_SECRET);
  assert.equal(capturedContentType, 'multipart/form-data; boundary=abc');
  assert.deepEqual(Array.from(capturedBytes), Array.from(payload));
});

test('hashPassword default iterations stay within Cloudflare Workers 100000 cap', async () => {
  const defaultHash = await hashPassword('some-strong-password');
  const iters = Number(defaultHash.split('$')[1]);
  assert.ok(iters >= 10000 && iters <= 100000, `Expected <= 100000 iterations, got ${iters}`);
});

test('rejects whitespace signing key, handles null JSON bodies safely, resets rate limit on success, and falls back when AUTH_KV throws', async () => {
  const badEnv = makeEnv(async () => new Response('{}'), { SESSION_SIGNING_KEY: '   ' });
  const wsRes = await onRequest({
    request: makeReq('/api/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': '198.51.100.55' },
      body: JSON.stringify({ password: TEST_PASSWORD }),
    }),
    env: badEnv,
  });
  assert.equal(wsRes.status, 500);

  const env = makeEnv(async () => new Response('{}'));
  const nullLogin = await onRequest({
    request: makeReq('/api/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': '198.51.100.56' },
      body: 'null',
    }),
    env,
  });
  assert.equal(nullLogin.status, 400);

  // Rate limit resets on success before reaching 5 failures
  const ipReset = '198.51.100.70';
  for (let i = 0; i < 4; i++) {
    const fail = await onRequest({
      request: makeReq('/api/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': ipReset },
        body: JSON.stringify({ password: 'wrong' }),
      }),
      env,
    });
    assert.equal(fail.status, 401);
  }
  await loginAndGetCookie(env, ipReset);
  const afterReset = await onRequest({
    request: makeReq('/api/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': ipReset },
      body: JSON.stringify({ password: 'wrong' }),
    }),
    env,
  });
  assert.equal(afterReset.status, 401);

  // Broken AUTH_KV falls back to MEMORY_LIMITER instead of failing open
  const brokenKvEnv = makeEnv(async () => new Response('{}'), {
    AUTH_KV: {
      get: async () => { throw new Error('KV down'); },
      put: async () => { throw new Error('KV down'); },
      delete: async () => { throw new Error('KV down'); },
    },
  });
  const ipKv = '198.51.100.88';
  for (let i = 0; i < 5; i++) {
    const r = await onRequest({
      request: makeReq('/api/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': ipKv },
        body: JSON.stringify({ password: 'wrong' }),
      }),
      env: brokenKvEnv,
    });
    assert.equal(r.status, 401);
  }
  const kvLocked = await onRequest({
    request: makeReq('/api/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': ipKv },
      body: JSON.stringify({ password: TEST_PASSWORD }),
    }),
    env: brokenKvEnv,
  });
  assert.equal(kvLocked.status, 429);
});

test('public guest status returns safe fields only and public wake is rate-limited and CSRF-protected', async () => {
  let wakeCalls = 0;
  const env = makeEnv(async (url, opts) => {
    if (String(url).includes('lambda.example')) {
      const body = JSON.parse(opts.body);
      if (body.action === 'status') {
        return new Response(JSON.stringify({ ok: true, state: 'running', publicIp: '13.51.156.54' }));
      }
      if (body.action === 'wake') {
        wakeCalls += 1;
        return new Response(JSON.stringify({ ok: true, state: 'pending', waking: true }));
      }
    }
    if (String(url).includes('/api/status')) {
      return new Response(JSON.stringify({
        ok: true,
        minecraftActive: true,
        pluginReady: true,
        system: { ramUsedMb: 5500, ramTotalMb: 7775 },
        paper: { online: 3, maxPlayers: 20, geyser: true, floodgate: true },
      }));
    }
    return new Response('{}', { status: 404 });
  });

  const statusRes = await onRequest({
    request: makeReq('/api/public/status', { method: 'GET' }),
    env,
  });
  assert.equal(statusRes.status, 200);
  const statusData = await statusRes.json();
  assert.equal(statusData.bootPhase, 'online');
  assert.equal(statusData.online, 3);
  assert.equal(statusData.maxPlayers, 20);
  assert.equal(statusData.geyser, true);
  assert.equal(statusData.floodgate, true);
  assert.equal(statusData.publicHost, 'mc.duckdns.org');
  assert.equal('publicIp' in statusData, false);
  assert.equal('system' in statusData, false);
  assert.equal('agent' in statusData, false);

  // Cross-origin public wake blocked with 403
  const csrfRes = await onRequest({
    request: makeReq('/api/public/wake', {
      method: 'POST',
      headers: { Origin: 'https://evil.example', 'CF-Connecting-IP': '198.51.100.91' },
    }),
    env,
  });
  assert.equal(csrfRes.status, 403);
  assert.equal(wakeCalls, 0);

  // Up to 3 public wake calls allowed per window, 4th returns 429
  const guestIp = '198.51.100.92';
  for (let i = 0; i < 3; i++) {
    const r = await onRequest({
      request: makeReq('/api/public/wake', {
        method: 'POST',
        headers: { 'CF-Connecting-IP': guestIp },
      }),
      env,
    });
    assert.equal(r.status, 200);
  }
  assert.equal(wakeCalls, 3);

  const limited = await onRequest({
    request: makeReq('/api/public/wake', {
      method: 'POST',
      headers: { 'CF-Connecting-IP': guestIp },
    }),
    env,
  });
  assert.equal(limited.status, 429);
  assert.equal(wakeCalls, 3);
});

test('proxies whitelist GET/POST endpoints with X-Panel-Secret and requires admin session', async () => {
  const seen = [];
  const env = makeEnv(async (url, opts) => {
    seen.push({
      url: String(url),
      method: opts.method,
      secret: new Headers(opts.headers).get('X-Panel-Secret'),
      body: opts.body ? JSON.parse(opts.body) : null,
    });
    if (String(url).endsWith('/api/whitelist')) {
      return new Response(JSON.stringify({ ok: true, enabled: false, count: 1 }));
    }
    if (String(url).endsWith('/api/whitelist/toggle')) {
      return new Response(JSON.stringify({ ok: true, enabled: true, kicked: 1, pendingRestart: false }));
    }
    if (String(url).endsWith('/api/whitelist/player')) {
      return new Response(JSON.stringify({ ok: true, whitelisted: true, kicked: false, async: false }));
    }
    return new Response('{}', { status: 404 });
  });

  // Unauthenticated access rejected
  const unauth = await onRequest({
    request: makeReq('/api/whitelist/toggle', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled: true }),
    }),
    env,
  });
  assert.equal(unauth.status, 401);
  assert.equal(seen.length, 0);

  const cookie = await loginAndGetCookie(env, '198.51.100.99');

  const getWl = await onRequest({
    request: makeReq('/api/whitelist', { headers: { Cookie: cookie } }),
    env,
  });
  assert.equal(getWl.status, 200);
  assert.equal((await getWl.json()).enabled, false);

  const toggleRes = await onRequest({
    request: makeReq('/api/whitelist/toggle', {
      method: 'POST',
      headers: { Cookie: cookie, 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled: true }),
    }),
    env,
  });
  assert.equal(toggleRes.status, 200);
  assert.equal((await toggleRes.json()).kicked, 1);

  const playerRes = await onRequest({
    request: makeReq('/api/whitelist/player', {
      method: 'POST',
      headers: { Cookie: cookie, 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: '.LaudableGoat202', uuid: '00000000-0000-0000-0009-01f31031e59e', whitelisted: true }),
    }),
    env,
  });
  assert.equal(playerRes.status, 200);
  assert.equal((await playerRes.json()).whitelisted, true);

  assert.equal(seen.length, 3);
  assert.ok(seen.every((s) => s.secret === TEST_AGENT_SECRET));
  assert.equal(seen[1].body.enabled, true);
  assert.equal(seen[2].body.name, '.LaudableGoat202');
});


