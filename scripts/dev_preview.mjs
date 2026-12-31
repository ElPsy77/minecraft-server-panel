#!/usr/bin/env node
/**
 * Local full-stack preview server for BlockPanel AWS:
 * - Serves web/ static assets
 * - Routes /api/* through the real Cloudflare Pages Functions handler (functions/api/[[path]].js)
 * - Runs a real local Python agent (aws-agent/panel_agent.py) against a temporary MC directory
 * - Provides an in-process mock Paper plugin & mock AWS Lambda state machine
 */
import http from 'node:http';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { onRequest } from '../functions/api/[[path]].js';
import { hashPassword } from './hash_password.mjs';

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const WEB_DIR = path.join(REPO_ROOT, 'web');
const PORT = Number.parseInt(process.env.PREVIEW_PORT || '8788', 10);
const PASSWORD = process.env.PREVIEW_PASSWORD || 'aws-panel-demo-2026';
const WAKE_DELAY_MS = Number.parseInt(process.env.PREVIEW_WAKE_DELAY_MS || '1800', 10);
const AGENT_SECRET = 'preview-agent-secret';
const PLUGIN_TOKEN = 'preview-plugin-token';
const LAMBDA_SECRET = 'preview-lambda-secret';
const SIGNING_KEY = 'preview-signing-key-0123456789abcdef0123456789abcdef';

// Prepare temporary MC root
const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'blockpanel-preview-'));
fs.mkdirSync(path.join(tmpRoot, 'world'), { recursive: true });
fs.mkdirSync(path.join(tmpRoot, 'plugins'), { recursive: true });
fs.mkdirSync(path.join(tmpRoot, 'pending-plugins'), { recursive: true });
fs.mkdirSync(path.join(tmpRoot, 'logs'), { recursive: true });
fs.writeFileSync(path.join(tmpRoot, 'world', 'level.dat'), Buffer.alloc(1024 * 64, 1));
fs.writeFileSync(path.join(tmpRoot, 'server.properties'), 'level-name=world\nview-distance=8\nsimulation-distance=6\n');
for (const jar of ['BlockPanel-2.0.0.jar', 'Geyser-Spigot.jar', 'floodgate-spigot.jar', 'Chunky.jar']) {
  fs.writeFileSync(path.join(tmpRoot, 'plugins', jar), Buffer.from('PK\x03\x04preview-jar'));
}
fs.writeFileSync(
  path.join(tmpRoot, 'logs', 'latest.log'),
  [
    '[21:00:01 INFO]: Starting minecraft server version 26.3',
    '[21:00:04 INFO]: Loading level "world" (custom spawn preserved)',
    '[21:00:07 INFO]: [floodgate] Took 112ms to boot Floodgate',
    '[21:00:09 INFO]: [Geyser-Spigot] Started Geyser on 0.0.0.0:19132 (UDP)',
    '[21:00:10 WARN]: Server is running in offline/insecure mode (protected by AuthMe + Floodgate)',
    '[21:00:12 INFO]: [BlockPanel] BlockPanel API listening on 127.0.0.1:8766',
    '[21:00:12 INFO]: Done (11.4s)! For help, type "help"',
    '[21:05:18 INFO]: .AlexPhone (Bedrock) joined the game',
    '[21:05:30 INFO]: Steve (Java) joined the game',
  ].join('\n') + '\n'
);

const meminfoPath = path.join(tmpRoot, 'meminfo');
fs.writeFileSync(
  meminfoPath,
  'MemTotal:       7969176 kB\nMemAvailable:   2140000 kB\nSwapTotal:      2097152 kB\nSwapFree:       1966080 kB\n'
);

const state = {
  ec2State: process.env.PREVIEW_INITIAL_STATE === 'stopped' ? 'stopped' : 'running',
  mcActive: process.env.PREVIEW_INITIAL_STATE !== 'stopped',
  scheduled: false,
  scheduledUntil: 0,
  whitelistEnabled: true,
  viewDistance: 8,
  simulationDistance: 6,
  players: [
    { name: 'Steve', id: '550e8400-e29b-41d4-a716-446655440000', online: true, bedrock: false, whitelisted: true, mode: 'Выживание', role: 'Администратор', keepInventory: true, seen: 'Сейчас' },
    { name: '.AlexPhone', id: '00000000-0000-0000-0009-01f012345678', online: true, bedrock: true, whitelisted: false, mode: 'Выживание', role: 'Игрок', keepInventory: false, seen: 'Сейчас' },
    { name: 'Kira_MC', id: '660e8400-e29b-41d4-a716-446655440011', online: false, bedrock: false, whitelisted: true, mode: 'Творческий', role: 'Модератор', keepInventory: true, seen: '2 ч назад' },
  ],
};

function readBody(req) {
  return new Promise((resolve) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf-8')));
  });
}

// Mock Paper plugin HTTP server
const pluginSrv = http.createServer(async (req, res) => {
  if (req.headers.authorization !== `Bearer ${PLUGIN_TOKEN}`) {
    res.writeHead(401, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'Unauthorized' }));
    return;
  }
  const send = (code, data) => {
    const buf = Buffer.from(JSON.stringify(data));
    res.writeHead(code, { 'Content-Type': 'application/json', 'Content-Length': buf.length });
    res.end(buf);
  };

  if (req.method === 'GET' && req.url === '/api/metrics') {
    const online = state.players.filter((p) => p.online).length;
    return send(200, {
      ok: true,
      online,
      maxPlayers: 20,
      tps: [20.0, 19.96, 19.92],
      mspt: 12.4,
      world: 'world',
      geyser: true,
      floodgate: true,
      whitelistEnabled: state.whitelistEnabled,
      viewDistance: state.viewDistance,
      simulationDistance: state.simulationDistance,
      seed: null,
    });
  }
  if (req.method === 'GET' && req.url === '/api/players') {
    return send(200, {
      players: state.players,
      online: state.players.filter((p) => p.online).length,
      maxPlayers: 20,
      whitelistEnabled: state.whitelistEnabled,
    });
  }
  if (req.method === 'GET' && req.url === '/api/whitelist') {
    return send(200, {
      ok: true,
      enabled: state.whitelistEnabled,
      count: state.players.filter((p) => p.whitelisted).length,
    });
  }
  if (req.method === 'GET' && req.url === '/api/stop/schedule') {
    const rem = state.scheduled ? Math.max(0, Math.ceil((state.scheduledUntil - Date.now()) / 1000)) : 0;
    if (rem === 0) state.scheduled = false;
    return send(200, { ok: true, scheduled: state.scheduled, remainingSeconds: rem });
  }
  if (req.method === 'GET' && req.url === '/api/settings/chunks') {
    return send(200, { viewDistance: state.viewDistance, simulationDistance: state.simulationDistance });
  }

  const raw = await readBody(req);
  const body = raw ? JSON.parse(raw) : {};
  if (req.method === 'POST' && req.url === '/api/add') {
    const exists = state.players.find((p) => p.name.toLowerCase() === String(body.name).toLowerCase());
    if (!exists) {
      state.players.push({
        name: body.name,
        id: `pending-${String(body.name).toLowerCase()}`,
        online: false,
        bedrock: String(body.name).startsWith('.'),
        whitelisted: Boolean(body.whitelist),
        mode: 'Выживание',
        role: body.role || 'Игрок',
        keepInventory: false,
        seen: 'Ожидает входа',
      });
    } else if (body.whitelist) {
      exists.whitelisted = true;
    }
    return send(200, { ok: true, whitelisted: Boolean(body.whitelist) });
  }
  if (req.method === 'POST' && req.url === '/api/whitelist/toggle') {
    state.whitelistEnabled = Boolean(body.enabled);
    let kicked = 0;
    if (state.whitelistEnabled) {
      for (const p of state.players) {
        if (p.online && !p.whitelisted && p.role !== 'Администратор') {
          p.online = false;
          p.seen = 'Только что';
          kicked += 1;
        }
      }
    }
    return send(200, { ok: true, enabled: state.whitelistEnabled, kicked, pendingRestart: false });
  }
  if (req.method === 'POST' && req.url === '/api/whitelist/player') {
    const p = state.players.find((x) => x.id === body.uuid || x.name === body.name);
    if (p) {
      p.whitelisted = Boolean(body.whitelisted);
    }
    return send(200, { ok: true, whitelisted: Boolean(body.whitelisted), async: false });
  }
  if (req.method === 'POST' && req.url === '/api/mode') {
    const p = state.players.find((x) => x.name === body.name);
    if (p) p.mode = body.mode;
    return send(200, { ok: true });
  }
  if (req.method === 'POST' && req.url === '/api/role') {
    const p = state.players.find((x) => x.name === body.name);
    if (p) p.role = body.role;
    return send(200, { ok: true });
  }
  if (req.method === 'POST' && req.url === '/api/keep-inventory') {
    const p = state.players.find((x) => x.name === body.name);
    if (p) p.keepInventory = Boolean(body.enabled);
    return send(200, { ok: true, enabled: Boolean(body.enabled) });
  }
  if (req.method === 'POST' && req.url === '/api/settings/chunks') {
    state.viewDistance = Number(body.viewDistance);
    state.simulationDistance = Number(body.simulationDistance);
    return send(200, { ok: true, viewDistance: state.viewDistance, simulationDistance: state.simulationDistance, pendingRestart: false });
  }
  if (req.method === 'POST' && req.url === '/api/stop/schedule') {
    state.scheduled = true;
    state.scheduledUntil = Date.now() + Number(body.delaySeconds || 60) * 1000;
    return send(200, { ok: true, scheduled: true, remainingSeconds: Number(body.delaySeconds || 60) });
  }
  if (req.method === 'POST' && req.url === '/api/stop/cancel') {
    state.scheduled = false;
    state.scheduledUntil = 0;
    return send(200, { ok: true, scheduled: false, remainingSeconds: 0 });
  }
  if (req.method === 'GET' && req.url === '/__preview/active') {
    return send(200, { active: state.mcActive });
  }
  if (req.method === 'POST' && req.url === '/__preview/start') {
    state.mcActive = true;
    return send(200, { ok: true });
  }
  if (req.method === 'POST' && req.url === '/api/stop') {
    state.mcActive = false;
    return send(200, { ok: true });
  }
  send(404, { error: 'Not found' });
});

await new Promise((r) => pluginSrv.listen(0, '127.0.0.1', r));
const pluginPort = pluginSrv.address().port;

// Spawn real panel_agent.py running inside preview wrapper so sleep/wake stay synced with mock EC2 state
const pyWrapper = `
import importlib.util, json, sys, urllib.request
from pathlib import Path
spec = importlib.util.spec_from_file_location("panel_agent", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
sys.modules["panel_agent"] = mod
spec.loader.exec_module(mod)
plugin_port = sys.argv[4]
def is_active():
    try:
        req = urllib.request.Request(f"http://127.0.0.1:{plugin_port}/__preview/active", headers={"Authorization": "Bearer ${PLUGIN_TOKEN}"})
        with urllib.request.urlopen(req, timeout=1.0) as r:
            return bool(json.loads(r.read().decode("utf-8")).get("active", False))
    except Exception:
        return False
def svc_action(cmd):
    if cmd == "stop":
        urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{plugin_port}/api/stop", data=b"{}", headers={"Authorization": "Bearer ${PLUGIN_TOKEN}", "Content-Type": "application/json"}, method="POST"), timeout=2.0)
    elif cmd in ("start", "restart"):
        urllib.request.urlopen(urllib.request.Request(f"http://127.0.0.1:{plugin_port}/__preview/start", data=b"{}", headers={"Authorization": "Bearer ${PLUGIN_TOKEN}", "Content-Type": "application/json"}, method="POST"), timeout=2.0)
    return True
def poweroff():
    print("POWEROFF_SIGNAL", flush=True)
cfg = mod.AgentConfig(
    mc_root=Path(sys.argv[2]),
    shared_secret="${AGENT_SECRET}",
    bind="127.0.0.1",
    port=int(sys.argv[3]),
    plugin_api_url=f"http://127.0.0.1:{plugin_port}",
    plugin_api_token="${PLUGIN_TOKEN}",
    meminfo_path=Path(sys.argv[5]),
    service_is_active=is_active,
    service_action=svc_action,
    poweroff_fn=poweroff,
    uptime_fn=lambda: 3720.0,
    loadavg_fn=lambda: (0.18, 0.24, 0.19),
)
srv, _ = mod.create_server(cfg)
print(f"AGENT_PORT={srv.server_port}", flush=True)
srv.serve_forever()
`;

const agentProc = spawn('python3', ['-c', pyWrapper, path.join(REPO_ROOT, 'aws-agent', 'panel_agent.py'), tmpRoot, '0', String(pluginPort), meminfoPath], {
  stdio: ['ignore', 'pipe', 'inherit'],
});

const agentPort = await new Promise((resolve) => {
  agentProc.stdout.on('data', (chunk) => {
    const text = chunk.toString('utf-8');
    const m = text.match(/AGENT_PORT=(\d+)/);
    if (m) resolve(Number(m[1]));
    if (text.includes('POWEROFF_SIGNAL')) {
      state.ec2State = 'stopped';
      state.mcActive = false;
    }
  });
});

const passwordHash = await hashPassword(PASSWORD, 10000);
const env = {
  PANEL_PASSWORD_HASH: passwordHash,
  SESSION_SIGNING_KEY: SIGNING_KEY,
  LAMBDA_URL: 'https://preview-lambda.local/',
  LAMBDA_SECRET,
  AWS_AGENT_URL: `http://127.0.0.1:${agentPort}`,
  AGENT_SHARED_SECRET: AGENT_SECRET,
  PUBLIC_SERVER_HOST: 'friends-mc.duckdns.org',
  JAVA_PORT: '25565',
  BEDROCK_PORT: '19132',
  SEED_MAP_URL: '',
  FETCH_IMPL: async (url, init) => {
    const u = String(url);
    if (u.startsWith('https://preview-lambda.local')) {
      const body = JSON.parse(init.body || '{}');
      if (body.action === 'status') {
        return new Response(JSON.stringify({ ok: true, state: state.ec2State, publicIp: state.ec2State === 'running' ? '3.71.142.88' : '' }), { status: 200 });
      }
      if (body.action === 'wake') {
        if (state.ec2State === 'stopped') {
          state.ec2State = 'pending';
          setTimeout(() => {
            fetch(`http://127.0.0.1:${agentPort}/api/start`, {
              method: 'POST',
              headers: { 'X-Panel-Secret': AGENT_SECRET, 'Content-Type': 'application/json' },
              body: '{}',
            }).catch(() => {});
            state.ec2State = 'running';
            state.mcActive = true;
          }, WAKE_DELAY_MS);
          return new Response(JSON.stringify({ ok: true, state: 'pending', waking: true }), { status: 200 });
        }
        return new Response(JSON.stringify({ ok: true, state: state.ec2State }), { status: 200 });
      }
      if (body.action === 'force_stop') {
        state.ec2State = 'stopped';
        state.mcActive = false;
        return new Response(JSON.stringify({ ok: true, state: 'stopped' }), { status: 200 });
      }
    }
    if (u.includes('/api/sleep')) {
      setTimeout(() => {
        state.ec2State = 'stopped';
        state.mcActive = false;
      }, 150);
    }
    return fetch(url, init);
  },
};

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.svg': 'image/svg+xml',
};

const mainSrv = http.createServer(async (req, res) => {
  const hostHeader = req.headers.host || `127.0.0.1:${PORT}`;
  const url = new URL(req.url || '/', `http://${hostHeader}`);
  if (url.pathname.startsWith('/api/')) {
    const headers = new Headers();
    for (const [k, v] of Object.entries(req.headers)) {
      if (v !== undefined) headers.set(k, Array.isArray(v) ? v.join(', ') : v);
    }
    const init = { method: req.method, headers };
    if (req.method !== 'GET' && req.method !== 'HEAD') {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      init.body = Buffer.concat(chunks);
    }
    const cfResp = await onRequest({ request: new Request(url.toString(), init), env });
    const outHeaders = {};
    cfResp.headers.forEach((val, key) => { outHeaders[key] = val; });
    const setCookies = cfResp.headers.getSetCookie?.() || [];
    if (setCookies.length) outHeaders['set-cookie'] = setCookies;
    res.writeHead(cfResp.status, outHeaders);
    res.end(Buffer.from(await cfResp.arrayBuffer()));
    return;
  }

  const file = url.pathname === '/' ? 'index.html' : url.pathname.replace(/^\/+/, '');
  const full = path.join(WEB_DIR, file);
  if (!full.startsWith(WEB_DIR) || !fs.existsSync(full) || !fs.statSync(full).isFile()) {
    res.writeHead(404);
    res.end('Not found');
    return;
  }
  const ext = path.extname(full);
  res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream', 'Cache-Control': 'no-store' });
  fs.createReadStream(full).pipe(res);
});

mainSrv.listen(PORT, '127.0.0.1', () => {
  console.log(`BlockPanel AWS preview running at http://localhost:${PORT} (password: ${PASSWORD})`);
});

function cleanup() {
  agentProc.kill('SIGTERM');
  pluginSrv.close();
  mainSrv.close();
  fs.rmSync(tmpRoot, { recursive: true, force: true });
  process.exit(0);
}
process.on('SIGINT', cleanup);
process.on('SIGTERM', cleanup);
