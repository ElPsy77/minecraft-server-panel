const SESSION_COOKIE = 'blockpanel_session';
const SESSION_TTL_MS = 12 * 60 * 60 * 1000;
const RATE_WINDOW_MS = 15 * 60 * 1000;
const RATE_MAX_FAILURES = 5;
const PUBLIC_WAKE_WINDOW_MS = 10 * 60 * 1000;
const PUBLIC_WAKE_MAX_CALLS = 3;
const MAX_LOGIN_BODY_BYTES = 1024;

const MEMORY_LIMITER = new Map();

const ALLOWED_AGENT_GET = new Set([
  '/api/players',
  '/api/settings/chunks',
  '/api/whitelist',
  '/api/stop/schedule',
  '/api/plugins',
  '/api/logs',
]);

const ALLOWED_AGENT_POST = new Set([
  '/api/add',
  '/api/role',
  '/api/mode',
  '/api/keep-inventory',
  '/api/settings/chunks',
  '/api/whitelist/toggle',
  '/api/whitelist/player',
  '/api/stop/schedule',
  '/api/stop/cancel',
  '/api/plugins/apply',
]);

export function resetRateLimiterForTests() {
  MEMORY_LIMITER.clear();
}

function jsonResponse(status, payload, extraHeaders = {}) {
  const headers = new Headers({
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
    ...extraHeaders,
  });
  return new Response(JSON.stringify(payload), { status, headers });
}

function bytesToBase64Url(bytes) {
  let binary = '';
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function base64UrlToBytes(str) {
  const padded = str.replace(/-/g, '+').replace(/_/g, '/') + '==='.slice((str.length + 3) % 4);
  const binary = atob(padded);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    out[i] = binary.charCodeAt(i);
  }
  return out;
}

function base64ToBytes(str) {
  const binary = atob(str);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    out[i] = binary.charCodeAt(i);
  }
  return out;
}

function timingSafeEqualBytes(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a[i] ^ b[i];
  }
  return diff === 0;
}

async function verifyPassword(password, storedHash) {
  if (!password || !storedHash || typeof storedHash !== 'string') return false;
  const parts = storedHash.split('$');
  if (parts.length !== 4 || parts[0] !== 'pbkdf2_sha256') return false;
  if (!/^\d+$/.test(parts[1])) return false;
  const iterations = Number.parseInt(parts[1], 10);
  if (!Number.isFinite(iterations) || iterations < 1000 || iterations > 100000) return false;

  let salt;
  let expected;
  try {
    salt = base64ToBytes(parts[2]);
    expected = base64ToBytes(parts[3]);
  } catch {
    return false;
  }
  if (salt.length < 8 || expected.length !== 32) return false;

  const keyMaterial = await crypto.subtle.importKey(
    'raw',
    new TextEncoder().encode(password),
    'PBKDF2',
    false,
    ['deriveBits']
  );
  const derived = new Uint8Array(
    await crypto.subtle.deriveBits(
      { name: 'PBKDF2', hash: 'SHA-256', salt, iterations },
      keyMaterial,
      expected.length * 8
    )
  );
  return timingSafeEqualBytes(derived, expected);
}

async function importHmacKey(secret) {
  return crypto.subtle.importKey(
    'raw',
    new TextEncoder().encode(secret),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign', 'verify']
  );
}

async function createSessionToken(signingKey) {
  const payloadObj = { exp: Date.now() + SESSION_TTL_MS, v: 1 };
  const payloadBytes = new TextEncoder().encode(JSON.stringify(payloadObj));
  const payloadB64 = bytesToBase64Url(payloadBytes);
  const key = await importHmacKey(signingKey);
  const sig = new Uint8Array(await crypto.subtle.sign('HMAC', key, new TextEncoder().encode(payloadB64)));
  return { token: `${payloadB64}.${bytesToBase64Url(sig)}`, exp: payloadObj.exp };
}

async function verifySessionToken(token, signingKey) {
  if (!token || !signingKey) return null;
  const dot = token.indexOf('.');
  if (dot <= 0) return null;
  const payloadB64 = token.slice(0, dot);
  const sigB64 = token.slice(dot + 1);
  try {
    const key = await importHmacKey(signingKey);
    const sigBytes = base64UrlToBytes(sigB64);
    const ok = await crypto.subtle.verify('HMAC', key, sigBytes, new TextEncoder().encode(payloadB64));
    if (!ok) return null;
    const payload = JSON.parse(new TextDecoder().decode(base64UrlToBytes(payloadB64)));
    if (!payload || payload.v !== 1 || typeof payload.exp !== 'number' || payload.exp <= Date.now()) {
      return null;
    }
    return payload;
  } catch {
    return null;
  }
}

function getCookie(request, name) {
  const raw = request.headers.get('Cookie') || '';
  for (const part of raw.split(';')) {
    const idx = part.indexOf('=');
    if (idx < 0) continue;
    if (part.slice(0, idx).trim() === name) {
      return part.slice(idx + 1).trim();
    }
  }
  return '';
}

function clientIp(request) {
  const cf = request.headers.get('CF-Connecting-IP');
  if (cf) return cf.trim();
  const fwd = request.headers.get('X-Forwarded-For');
  if (fwd) return fwd.split(',')[0].trim();
  return 'local';
}

function pruneMemoryLimiter(now) {
  if (MEMORY_LIMITER.size < 256) return;
  for (const [key, rec] of MEMORY_LIMITER.entries()) {
    if (rec.resetAt <= now) MEMORY_LIMITER.delete(key);
  }
}

async function readRateRecord(env, ip, { prefix = 'rl', windowMs = RATE_WINDOW_MS } = {}) {
  const key = `${prefix}:${ip}`;
  const now = Date.now();
  if (env.AUTH_KV) {
    try {
      const raw = await env.AUTH_KV.get(key);
      if (raw) {
        const rec = JSON.parse(raw);
        if (rec.resetAt > now) return rec;
      }
      return { count: 0, resetAt: now + windowMs };
    } catch {
      // Fall back to in-isolate limiter instead of failing open.
    }
  }
  pruneMemoryLimiter(now);
  const existing = MEMORY_LIMITER.get(key);
  if (existing && existing.resetAt > now) return existing;
  return { count: 0, resetAt: now + windowMs };
}

async function writeRateRecord(env, ip, record, { prefix = 'rl' } = {}) {
  const key = `${prefix}:${ip}`;
  if (env.AUTH_KV) {
    try {
      const ttlSeconds = Math.max(60, Math.ceil((record.resetAt - Date.now()) / 1000));
      await env.AUTH_KV.put(key, JSON.stringify(record), { expirationTtl: ttlSeconds });
      return;
    } catch {
      // Fall back to in-isolate limiter.
    }
  }
  pruneMemoryLimiter(Date.now());
  MEMORY_LIMITER.set(key, record);
}

async function clearRateRecord(env, ip, { prefix = 'rl' } = {}) {
  const key = `${prefix}:${ip}`;
  if (env.AUTH_KV) {
    try {
      await env.AUTH_KV.delete(key);
    } catch {
      // Also clear memory fallback below.
    }
  }
  MEMORY_LIMITER.delete(key);
}

function checkSameOrigin(request) {
  const expectedOrigin = new URL(request.url).origin;
  const origin = request.headers.get('Origin');
  if (origin) {
    try {
      return new URL(origin).origin === expectedOrigin;
    } catch {
      return false;
    }
  }
  const referer = request.headers.get('Referer');
  if (referer) {
    try {
      return new URL(referer).origin === expectedOrigin;
    } catch {
      return false;
    }
  }
  return true;
}

function sessionCookieHeader(value, requestUrl, maxAge) {
  const isHttps = new URL(requestUrl).protocol === 'https:';
  const parts = [
    `${SESSION_COOKIE}=${value}`,
    'HttpOnly',
    'Path=/',
    'SameSite=Lax',
    `Max-Age=${maxAge}`,
  ];
  if (isHttps) parts.push('Secure');
  return parts.join('; ');
}

function getFetch(env) {
  return typeof env.FETCH_IMPL === 'function' ? env.FETCH_IMPL : fetch;
}

async function callLambda(env, action) {
  if (!env.LAMBDA_URL || !env.LAMBDA_SECRET) {
    return { status: 500, data: { error: 'AWS Lambda не настроена (LAMBDA_URL / LAMBDA_SECRET)' } };
  }
  const f = getFetch(env);
  try {
    const resp = await f(env.LAMBDA_URL, {
      method: 'POST',
      headers: new Headers({
        'Content-Type': 'application/json',
        'X-Lambda-Secret': env.LAMBDA_SECRET,
      }),
      body: JSON.stringify({ action }),
      signal: AbortSignal.timeout(8000),
    });
    const text = await resp.text();
    let data = {};
    try {
      data = text ? JSON.parse(text) : {};
    } catch {
      data = { error: text || 'Ошибка ответа AWS Lambda' };
    }
    return { status: resp.status, data };
  } catch {
    return { status: 502, data: { error: 'Не удалось связаться с AWS Lambda' } };
  }
}

async function callAgent(env, method, pathWithQuery, { body = undefined, headers = {}, timeoutMs = 6000 } = {}) {
  if (!env.AWS_AGENT_URL || !env.AGENT_SHARED_SECRET) {
    return jsonResponse(503, { error: 'AWS-агент не настроен (AWS_AGENT_URL / AGENT_SHARED_SECRET)' });
  }
  const base = env.AWS_AGENT_URL.replace(/\/+$/g, '');
  const reqHeaders = new Headers({
    'X-Panel-Secret': env.AGENT_SHARED_SECRET,
    ...headers,
  });
  const init = {
    method,
    headers: reqHeaders,
    signal: AbortSignal.timeout(timeoutMs),
  };
  if (body !== undefined) {
    init.body = body;
    init.duplex = 'half';
  }
  const f = getFetch(env);
  try {
    const resp = await f(`${base}${pathWithQuery}`, init);
    const outHeaders = new Headers({
      'Content-Type': resp.headers.get('Content-Type') || 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
    });
    return new Response(resp.body, { status: resp.status, headers: outHeaders });
  } catch {
    return jsonResponse(503, { error: 'Сервер AWS сейчас недоступен или запускается' });
  }
}

function computeBootPhase(ec2State, agent) {
  if (ec2State === 'stopped') return 'sleeping';
  if (ec2State === 'stopping' || ec2State === 'shutting-down' || agent?.sleepingSoon) return 'stopping';
  if (ec2State === 'pending') return 'ec2_starting';
  if (ec2State === 'running' && !agent) return 'ec2_booting';
  if (ec2State === 'running' && !agent.minecraftActive) return 'paper_stopped';
  if (ec2State === 'running' && agent.minecraftActive && !agent.pluginReady) return 'paper_starting';
  if (ec2State === 'running' && agent.minecraftActive && agent.pluginReady) return 'online';
  return 'unknown';
}

export async function onRequest(context) {
  const { request, env } = context;
  const url = new URL(request.url);
  const path = url.pathname;
  const method = request.method.toUpperCase();

  if (method === 'POST' || method === 'DELETE') {
    if (!checkSameOrigin(request)) {
      return jsonResponse(403, { error: 'Отклонён межсайтовый запрос' });
    }
  }

  const passwordHash = String(env.PANEL_PASSWORD_HASH || '').trim();
  const signingKey = String(env.SESSION_SIGNING_KEY || '').trim();

  if (path === '/api/login' && method === 'POST') {
    if (!passwordHash || signingKey.length < 32) {
      return jsonResponse(500, { error: 'Панель не настроена: задайте PANEL_PASSWORD_HASH и SESSION_SIGNING_KEY (минимум 32 символа)' });
    }

    const ip = clientIp(request);
    const record = await readRateRecord(env, ip);
    if (record.count >= RATE_MAX_FAILURES) {
      const retryAfterSeconds = Math.max(1, Math.ceil((record.resetAt - Date.now()) / 1000));
      return jsonResponse(
        429,
        { error: 'Слишком много неверных попыток. Подождите 15 минут.', retryAfterSeconds },
        { 'Retry-After': String(retryAfterSeconds) }
      );
    }

    const contentLength = Number.parseInt(request.headers.get('Content-Length') || '0', 10);
    if (contentLength > MAX_LOGIN_BODY_BYTES) {
      return jsonResponse(413, { error: 'Слишком большой запрос' });
    }
    const rawBytes = new Uint8Array(await request.arrayBuffer());
    if (rawBytes.length > MAX_LOGIN_BODY_BYTES) {
      return jsonResponse(413, { error: 'Слишком большой запрос' });
    }
    const raw = new TextDecoder().decode(rawBytes);
    let body;
    try {
      body = JSON.parse(raw || '{}');
    } catch {
      return jsonResponse(400, { error: 'Некорректный JSON' });
    }
    if (!body || typeof body !== 'object' || Array.isArray(body)) {
      return jsonResponse(400, { error: 'Ожидался JSON-объект' });
    }

    const password = typeof body.password === 'string' ? body.password : '';
    const valid = await verifyPassword(password, passwordHash);
    if (!valid) {
      const next = { count: record.count + 1, resetAt: record.resetAt };
      await writeRateRecord(env, ip, next);
      return jsonResponse(401, { error: 'Неверный пароль' });
    }

    await clearRateRecord(env, ip);
    const { token, exp } = await createSessionToken(signingKey);
    return jsonResponse(
      200,
      { ok: true, authenticated: true, expiresAt: exp },
      { 'Set-Cookie': sessionCookieHeader(token, request.url, Math.floor(SESSION_TTL_MS / 1000)) }
    );
  }

  if (path === '/api/logout' && method === 'POST') {
    return jsonResponse(
      200,
      { ok: true },
      { 'Set-Cookie': sessionCookieHeader('', request.url, 0) }
    );
  }

  if (path === '/api/public/status' && method === 'GET') {
    const lambda = await callLambda(env, 'status');
    const ec2State = lambda.status === 200 ? (lambda.data.state || 'unknown') : 'unknown';
    let agent = null;
    if (ec2State === 'running' && String(env.AWS_AGENT_URL || '').trim() && String(env.AGENT_SHARED_SECRET || '').trim()) {
      const agentResp = await callAgent(env, 'GET', '/api/status', { timeoutMs: 3500 });
      if (agentResp.ok) {
        try {
          agent = await agentResp.json();
        } catch {
          agent = null;
        }
      }
    }
    const paper = agent?.paper || null;
    return jsonResponse(200, {
      ok: true,
      ec2State,
      bootPhase: computeBootPhase(ec2State, agent),
      publicHost: env.PUBLIC_SERVER_HOST || 'server.duckdns.org',
      javaPort: Number.parseInt(env.JAVA_PORT || '25565', 10) || 25565,
      bedrockPort: Number.parseInt(env.BEDROCK_PORT || '19132', 10) || 19132,
      online: paper ? Number(paper.online || 0) : 0,
      maxPlayers: paper ? Number(paper.maxPlayers || 0) : 0,
      geyser: Boolean(paper?.geyser),
      floodgate: Boolean(paper?.floodgate),
    });
  }

  if (path === '/api/public/wake' && method === 'POST') {
    const ip = clientIp(request);
    const record = await readRateRecord(env, ip, { prefix: 'pwake', windowMs: PUBLIC_WAKE_WINDOW_MS });
    if (record.count >= PUBLIC_WAKE_MAX_CALLS) {
      const retryAfterSeconds = Math.max(1, Math.ceil((record.resetAt - Date.now()) / 1000));
      return jsonResponse(
        429,
        { error: 'Запрос на пробуждение уже отправлен. Подождите пару минут.', retryAfterSeconds },
        { 'Retry-After': String(retryAfterSeconds) }
      );
    }
    await writeRateRecord(env, ip, { count: record.count + 1, resetAt: record.resetAt }, { prefix: 'pwake' });
    const lambda = await callLambda(env, 'wake');
    if (lambda.status !== 200) {
      return jsonResponse(lambda.status, { error: lambda.data?.error || 'Не удалось разбудить сервер' });
    }
    return jsonResponse(200, {
      ok: true,
      state: lambda.data?.state || 'pending',
      waking: Boolean(lambda.data?.waking),
    });
  }

  const sessionToken = getCookie(request, SESSION_COOKIE);
  const session = signingKey.length >= 32 ? await verifySessionToken(sessionToken, signingKey) : null;
  if (!session) {
    return jsonResponse(401, { authenticated: false, error: 'Требуется вход по паролю' });
  }

  if (path === '/api/session' && method === 'GET') {
    return jsonResponse(200, { ok: true, authenticated: true, expiresAt: session.exp });
  }

  if (path === '/api/overview' && method === 'GET') {
    const lambda = await callLambda(env, 'status');
    const ec2State = lambda.status === 200 ? (lambda.data.state || 'unknown') : 'unknown';
    const publicIp = lambda.status === 200 ? (lambda.data.publicIp || '') : '';
    let agent = null;
    if (ec2State === 'running' && String(env.AWS_AGENT_URL || '').trim() && String(env.AGENT_SHARED_SECRET || '').trim()) {
      const agentResp = await callAgent(env, 'GET', '/api/status', { timeoutMs: 3500 });
      if (agentResp.ok) {
        try {
          agent = await agentResp.json();
        } catch {
          agent = null;
        }
      }
    }
    return jsonResponse(200, {
      ok: true,
      ec2State,
      bootPhase: computeBootPhase(ec2State, agent),
      publicHost: env.PUBLIC_SERVER_HOST || 'server.duckdns.org',
      publicIp,
      javaPort: Number.parseInt(env.JAVA_PORT || '25565', 10) || 25565,
      bedrockPort: Number.parseInt(env.BEDROCK_PORT || '19132', 10) || 19132,
      seedMapUrl: env.SEED_MAP_URL || '',
      lambdaError: lambda.status !== 200 ? (lambda.data.error || 'Ошибка Lambda') : '',
      agent,
    });
  }

  if (path === '/api/server/wake' && method === 'POST') {
    const lambda = await callLambda(env, 'wake');
    return jsonResponse(lambda.status, lambda.data);
  }

  if (path === '/api/server/sleep' && method === 'POST') {
    const raw = await request.text();
    let payload = {};
    try {
      const parsed = raw ? JSON.parse(raw) : {};
      payload = (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) ? parsed : {};
    } catch {
      payload = {};
    }
    if (payload.force === true) {
      const lambda = await callLambda(env, 'force_stop');
      return jsonResponse(lambda.status, lambda.data);
    }
    return callAgent(env, 'POST', '/api/sleep', {
      body: JSON.stringify({}),
      headers: { 'Content-Type': 'application/json' },
    });
  }

  if (path === '/api/server/start-mc' && method === 'POST') {
    return callAgent(env, 'POST', '/api/start', {
      body: '{}',
      headers: { 'Content-Type': 'application/json' },
    });
  }

  if (path === '/api/server/maintenance' && method === 'POST') {
    const raw = await request.text();
    return callAgent(env, 'POST', '/api/maintenance', {
      body: raw || '{}',
      headers: { 'Content-Type': 'application/json' },
    });
  }

  if (path === '/api/plugins/upload' && method === 'POST') {
    const headers = {};
    const ctype = request.headers.get('Content-Type');
    const clen = request.headers.get('Content-Length');
    if (ctype) headers['Content-Type'] = ctype;
    if (clen) headers['Content-Length'] = clen;
    return callAgent(env, 'POST', '/api/plugins/upload', {
      body: request.body,
      headers,
      timeoutMs: 120000,
    });
  }

  if (path.startsWith('/api/plugins/') && method === 'DELETE') {
    return callAgent(env, 'DELETE', path);
  }

  if (method === 'GET' && ALLOWED_AGENT_GET.has(path)) {
    return callAgent(env, 'GET', `${path}${url.search}`);
  }

  if (method === 'POST' && ALLOWED_AGENT_POST.has(path)) {
    const raw = await request.text();
    return callAgent(env, 'POST', path, {
      body: raw || '{}',
      headers: { 'Content-Type': 'application/json' },
    });
  }

  return jsonResponse(404, { error: 'Не найдено' });
}
