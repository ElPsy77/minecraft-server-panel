# BlockPanel AWS — Design Specification

Date: 2026-12-30
Status: Draft (pending user approval)

## 1. Intent & Why

Adapt the existing `minecraft-server-panel` (`BlockPanel`) repository from a Windows home-PC dashboard (LAN/Tailscale/Playit/Fabric+Paper) into a **24/7 free-hosted admin panel** for a **Paper 26.3 (Java 25)** server running on **AWS Free Tier (`m7i-flex.large`)** with:

- **Sleep-at-\$0 / Wake-in-60s lifecycle:** the EC2 instance powers off after 15–20 minutes of inactivity (`$0.00/hr`, dynamic IPv4 + DuckDNS, no Elastic IP) and wakes on demand via AWS Lambda (`ec2:StartInstances`). Because EC2 is stopped most of the time, the panel UI must stay online 24/7 on a free external host.
- **Mandatory PC + Mobile Crossplay:** Java Edition (`25565/tcp`) and Bedrock Edition (`19132/udp` via **Geyser-Spigot + Floodgate**) must work together cleanly, with clear connection addresses and Bedrock player support (`.` username prefix, client badge).
- **Prebuilt Spawn World Preservation:** the owner already has a prepared world with a spawn that will be uploaded to `/home/ubuntu/mc/world`. The panel and deploy scripts must never hardcode an old seed, overwrite worlds, or assume world generation from scratch.
- **Password-Only Access:** single admin password (no username field, no helper accounts), secured for public internet exposure.
- **Anti-AI-Slop UI Redesign:** replace the current minified, tiny-font (`8–10px`), neon-dashboard UI with a clean, legible, utilitarian server operations interface.
- **Integrity & Security Hardening:** fix all defects found in the repository audit (Windows-only `.bat`/PowerShell launch, missing Paper plugin Gradle build and `config.yml`, port 8765/8766 conflict, plaintext password echoed as token, unbounded HTTP body reads, lack of login rate limiting, duplicate UI directories, and second-JVM OOM risk on 7.6 GiB RAM).

---

## 2. Goals, Non-Goals, Anti-Goals

### Goals
1. **\$0/month hosting without buying a domain:** static frontend + serverless API proxy on **Cloudflare Pages** (`*.pages.dev`), backed by **DuckDNS + Caddy** (automatic Let's Encrypt HTTPS) on AWS EC2 and **AWS Lambda** (Always-Free) for EC2 wake/status.
2. **Password-only login hardened for the internet:** PBKDF2-SHA256 password verification on Cloudflare Pages Functions, signed `HttpOnly; Secure; SameSite=Lax` session cookie, and brute-force rate limiting.
3. **Full server lifecycle from one panel:**
   - When EC2 is `stopped`: show `Спит ($0/ч)` and a **«Разбудить сервер»** button that calls AWS Lambda and displays live startup phases (`EC2 запускается → Paper загружается → Онлайн`).
   - When EC2 is `running`: show live system vitals (RAM + Swap, CPU load, Disk + `world/` size, Paper TPS, online count, Geyser/Floodgate status), Java + Bedrock copyable addresses, player management, chunk settings, graceful shutdown scheduler (`30s / 1m / 5m`), immediate graceful sleep (`save-all → stop → poweroff`), pending `.jar` plugin management (upload up to 100 MB, list, delete, apply when stopped), and read-only recent log viewer (`latest.log`).
4. **Zero second JVM on AWS:** replace `PanelHost.java` (~150–250 MB RAM) with a zero-dependency **Python 3** `systemd` agent (`aws-agent/panel_agent.py`, ~15–20 MB RAM) to protect the 7.6 GiB RAM budget (`-Xms5G -Xmx5G` + 2 GB `/swapfile`).
5. **Clean Paper plugin build:** add Gradle build (`BlockPanel/build.gradle`) and default `config.yml` for `BlockPanel`, bind strictly to `127.0.0.1:8766`, enforce a 64 KB body cap, remove duplicate embedded HTML serving and insecure `/api/login`.
6. **Reproducible AWS setup & automated tests:** provide `deploy/aws/` configs/scripts (including Geyser/Floodgate crossplay, `ufw` with `19132/udp`, custom spawn world upload + `Chunky` around spawn, swap, `systemd`, `Caddyfile`, AWS Lambda) and automated tests for the Cloudflare Functions, Python agent, Paper plugin compilation, and rendered UI.

### Non-Goals
- Fabric runtime management, Fabric↔Paper switching, or Fabric→Paper world conversion (UI and host support removed; `BlockPanel/FabricBridge/` is left untouched in git as archived legacy code so no prior work is destroyed).
- Playit.gg tunnels, Tailscale integration, and multi-user helper accounts.
- Interactive web SSH/RCON terminal or arbitrary command execution from the browser (security boundary; read-only log tail is provided instead).
- Paid domains, paid VPS/hosting, or Elastic IP.

### Anti-Goals
- Running a second JVM on the AWS EC2 instance.
- Exposing `panel_agent.py` (`8765`) or `BlockPanel` (`8766`) directly on public interfaces (`0.0.0.0`).
- Sending AWS credentials, Lambda secrets, or agent shared secrets to the browser.
- Storing plaintext passwords in git or in browser `localStorage`/`sessionStorage`.
- Generic AI-slop dashboard patterns (4 colorful pastel icon KPI cards, glowing neon `LIVE` pills, `8–9px` micro-text, fake pagination `[1]`, dead buttons that only open toasts, minified unreadable CSS/JS blobs).

---

## 3. Hardware & Platform Constraints

- **AWS EC2:** `m7i-flex.large` — 2 vCPU (Intel Xeon 8488C), 7.6 GiB RAM, 24–25 GB NVMe SSD (Ubuntu Linux), server directory `/home/ubuntu/mc`.
- **Memory budget:** Paper uses `-Xms5G -Xmx5G` with Aikar G1GC flags + 2 GB `/swapfile` (`vm.swappiness=10`). Total overhead for `panel_agent.py` + `caddy` must stay under ~50 MB RAM combined.
- **Networking:** Dynamic public IPv4 updated on boot to `<subdomain>.duckdns.org`. `ufw` and AWS Security Group allow:
  - `22/tcp` (SSH)
  - `25565/tcp` (Minecraft Java Edition)
  - `19132/udp` (Minecraft Bedrock Edition via Geyser)
  - `443/tcp` (Caddy HTTPS API reverse proxy; plus `80/tcp` if using HTTP-01 ACME challenge, or `443`-only if TLS-ALPN-01 is used — Caddy supports TLS-ALPN-01 on `443/tcp` automatically when port 80 is closed, or HTTP-01 if 80 is open).
- **Minecraft stack:** Paper 26.3 on Java 25, `online-mode=false` (in-game auth via AuthMe/LibreLogin), Geyser-Spigot + Floodgate (Bedrock nicknames with `.` prefix), prebuilt custom spawn world uploaded into `/home/ubuntu/mc/world`.
- **Hosting payload limit:** Paper plugins like `Geyser-Spigot.jar` are ~15–20 MB. Free hosting must support `>= 50–100 MB` request bodies (Cloudflare Pages Free supports 100 MB; Vercel Hobby caps Serverless Functions at 4.5 MB).

---

## 4. Approaches Considered

### Approach 1: Cloudflare Pages + Cloudflare Named Tunnel (`cloudflared`)
- **How:** Cloudflare Pages hosts UI + API proxy; `cloudflared` on EC2 creates an outbound-only tunnel to Cloudflare so zero HTTP ports open in `ufw`.
- **Tradeoff:** Best firewall posture, but permanent Named Tunnels require owning a custom domain managed by Cloudflare. Rejected because the goal is `$0` with no domain purchase.

### Approach 2 (Selected): Cloudflare Pages (`*.pages.dev`) + DuckDNS + Caddy on AWS + AWS Lambda
- **How:**
  - **Cloudflare Pages** hosts the static UI (`web/`) and Pages Functions (`functions/api/[[path]].js`) on a free `*.pages.dev` HTTPS URL with a 100 MB request body limit (sufficient for uploading `Geyser-Spigot.jar` and other plugins).
  - **AWS Lambda** (Python 3.12, Function URL, Always-Free) handles EC2 `describe_instances` / `start_instances` / emergency `stop_instances` while EC2 is asleep.
  - **On EC2 (when awake):** `ddns-update.service` updates `<subdomain>.duckdns.org`; **Caddy** terminates Let's Encrypt HTTPS on port `443/tcp` and forwards `/api/*` to `127.0.0.1:8765` only if the `X-Panel-Secret` header matches; **`panel_agent.py`** manages `minecraft.service`, Linux metrics, plugin uploads, logs, and proxies in-game actions to **`BlockPanel`** (`127.0.0.1:8766`).
- **Tradeoff:** Requires opening `443/tcp` (and optionally `80/tcp` for HTTP-01 ACME) in `ufw`/AWS SG, mitigated by Caddy rejecting every request without the high-entropy `X-Panel-Secret` header before reaching the Python agent. Completely `$0`, no domain purchase, no third-party VPN accounts, works with dynamic IPv4, and supports 100 MB `.jar` uploads.

### Approach 3: Cloudflare Pages / Vercel + Tailscale Funnel
- **How:** Tailscale Funnel exposes a free `*.ts.net` HTTPS endpoint without opening `443/tcp`.
- **Tradeoff:** Adds another external account/service and extra daemon lifecycle complexity on EC2 compared to Caddy + DuckDNS (which is already part of the AWS server plan).

---

## 5. System Architecture & Data Flow

```text
Browser (HTTPS)
   │  (cookie: blockpanel_session, HttpOnly; Secure; SameSite=Lax)
   ▼
Cloudflare Pages (*.pages.dev)
   ├── Static UI (web/: index.html, styles.css, app.js)
   └── Pages Functions (functions/api/[[path]].js)
         ├── Auth: POST /api/login (password-only, PBKDF2-SHA256, rate limit)
         ├── EC2 Lifecycle ──(X-Lambda-Secret)──► AWS Lambda Function URL
         │                                          └── EC2 API (Describe / Start / Stop)
         └── Server API ─────(X-Panel-Secret)───► https://<name>.duckdns.org:443 (Caddy)
                                                    └── 127.0.0.1:8765 (panel_agent.py)
                                                          ├── systemd (minecraft.service, poweroff)
                                                          ├── Linux vitals (/proc, df, world size)
                                                          ├── pending-plugins/ (.jar upload/apply)
                                                          ├── logs/latest.log (read-only tail)
                                                          └── 127.0.0.1:8766 (BlockPanel Paper plugin)
```

---

## 6. Component Specifications

### 6.1 Cloudflare Pages Functions (`functions/api/[[path]].js`)

**Environment variables (Cloudflare Pages Secrets):**
- `PANEL_PASSWORD_HASH`: `pbkdf2_sha256$<iterations>$<base64_salt>$<base64_hash>` (helper script `scripts/hash_password.mjs` provided to generate it).
- `SESSION_SIGNING_KEY`: 32+ byte random hex string used to HMAC-SHA256 sign session cookies.
- `LAMBDA_URL`: AWS Lambda Function URL for EC2 status/wake/force-stop.
- `LAMBDA_SECRET`: shared secret header (`X-Lambda-Secret`) for Lambda.
- `AWS_AGENT_URL`: `https://<subdomain>.duckdns.org` (base URL of Caddy on EC2).
- `AGENT_SHARED_SECRET`: shared secret header (`X-Panel-Secret`) for Caddy + `panel_agent.py`.
- `PUBLIC_SERVER_HOST`: `<subdomain>.duckdns.org` (returned to UI for Java/Bedrock connection cards even while EC2 is stopped).
- `BEDROCK_PORT`: `19132` (default).
- `JAVA_PORT`: `25565` (default).
- `SEED_MAP_URL` (optional): empty by default; if set, shows an external link to the world map.
- Optional KV namespace binding `AUTH_KV` for distributed login rate limiting (graceful fallback to in-isolate Map limiter when KV is not bound).

**Authentication & Rate Limiting:**
- `POST /api/login`: expects `{ "password": "..." }` (no username). Rejects empty body or oversized payloads (>1 KB).
- Rate limit per client IP (`CF-Connecting-IP`): max **5 failed attempts per 15-minute window** → returns `429` with `retryAfterSeconds`. Successful login clears the counter.
- Password check uses Web Crypto PBKDF2-SHA256 + constant-time byte comparison.
- Issues stateless signed token `base64url(payload).base64url(hmac)` where payload is `{ "exp": <epochMs>, "v": 1 }` (12-hour TTL), stored in `Set-Cookie: blockpanel_session=...; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=43200`.
- `POST /api/logout`: clears `blockpanel_session` (`Max-Age=0`).
- `GET /api/session`: returns `{ "authenticated": true, "expiresAt": ... }` or `401`.
- CSRF protection on all state-changing `POST`/`DELETE` requests: verifies `Origin` (or `Referer`) matches the request host when present.

**Lifecycle & Proxy Endpoints (all require valid session):**
- `GET /api/overview`: calls Lambda `status` first. Always returns `{ ec2State, publicHost, javaPort, bedrockPort, seedMapUrl }`. If `ec2State === "running"`, also calls `AWS_AGENT_URL/api/status` (with short timeout ~3.5s) and attaches `agent` data (`minecraftActive`, `pluginReady`, `system`, `paper`, `scheduledStop`, `maintenanceUntil`, `world`). If `ec2State === "running"` but Caddy/agent isn't up yet, returns `bootPhase: "ec2_booting"` instead of throwing an error.
- `POST /api/server/wake`: calls Lambda `wake`; returns updated `ec2State`.
- `POST /api/server/sleep`: if EC2 is running and agent is reachable, forwards to `AWS_AGENT_URL/api/sleep` (graceful `save-all → stop → poweroff`). Accepts optional `{ "force": true }` to call Lambda `force_stop` only after explicit confirmation if agent is unresponsive.
- Proxy pass-through for running server:
  - `POST /api/server/start-mc` → agent `/api/start` (starts Paper when EC2 is running and `minecraft.service` is inactive)
  - `POST /api/server/maintenance` → agent `/api/maintenance` (toggles auto-sleep pause with a hard 2-hour auto-expiry for `Chunky` pre-generation or map/plugin maintenance)
  - `GET /api/players`, `POST /api/role`, `POST /api/mode`, `POST /api/keep-inventory`, `POST /api/add`
  - `GET /api/settings/chunks`, `POST /api/settings/chunks`
  - `GET /api/stop/schedule`, `POST /api/stop/schedule`, `POST /api/stop/cancel` (coordinated by `panel_agent.py`, supporting `{ delaySeconds: 30|60|300, sleepEc2: true|false }`)
  - `GET /api/plugins`, `POST /api/plugins/upload` (streams raw `multipart/form-data` body directly without buffering into JSON), `DELETE /api/plugins/:name`, `POST /api/plugins/apply`
  - `GET /api/logs`

### 6.2 AWS Lambda Controller (`deploy/lambda/ec2_controller.py`)
- Runtime: Python 3.12, zero pip dependencies (`boto3` built-in).
- Env vars: `INSTANCE_ID`, `LAMBDA_SECRET`.
- Validates `X-Lambda-Secret` using `hmac.compare_digest`.
- Routes (`POST` JSON `{ "action": "status" | "wake" | "force_stop" }`):
  - `status`: calls `ec2.describe_instances(InstanceIds=[INSTANCE_ID])` → returns `{ state, publicIp, launchTime }`.
  - `wake`: if `stopped`, calls `ec2.start_instances`; if `pending`/`running`, returns current state idempotently; if `stopping`, returns `409` ("Сервер сейчас выключается, подождите ~15 секунд").
  - `force_stop`: calls `ec2.stop_instances(InstanceIds=[INSTANCE_ID])`.
- Ships with `deploy/lambda/iam-policy.json` scoped strictly to the single EC2 instance ARN.

### 6.3 Lightweight Linux Agent (`aws-agent/panel_agent.py`)
- Runtime: Ubuntu system Python 3.10+ (`ThreadingHTTPServer`), zero external packages, ~15–20 MB RAM.
- Configuration via environment variables (loaded by `systemd` from `/etc/blockpanel/agent.env`, `chmod 600`):
  - `MC_ROOT` (default `/home/ubuntu/mc`)
  - `MC_SERVICE` (default `minecraft.service`)
  - `AGENT_BIND` (default `127.0.0.1`), `AGENT_PORT` (default `8765`)
  - `PLUGIN_API_URL` (default `http://127.0.0.1:8766`)
  - `AGENT_SHARED_SECRET`, `PLUGIN_API_TOKEN`
  - `ALLOW_SYSTEM_ACTIONS` (`true` on AWS, `false` in isolated test mode)
- Security:
  - Rejects any request without matching `X-Panel-Secret` (`hmac.compare_digest`).
  - Caps JSON request bodies at 16 KB.
  - Streams `.jar` multipart uploads directly to a temp file in `pending-plugins/`, verifying:
    - size <= 100 MB,
    - `.jar` extension + safe filename regex (`[A-Za-z0-9._-]{1,120}`),
    - valid ZIP magic bytes (`PK\x03\x04`) so non-ZIP/corrupt files are rejected before saving.
  - Path traversal protection (`Path.resolve()` containment checks) on plugin upload/delete/apply and world size scan.
- Functionality:
  - **System vitals:** parses `/proc/meminfo` (total/used/available RAM + Swap total/used), `os.getloadavg()` (1m/5m/15m CPU load + core count), `shutil.disk_usage(MC_ROOT)` (total/used/free GB), and cached (60s TTL) directory size of active world (`level-name` from `server.properties`, including `_nether` and `_the_end` if present).
  - **Minecraft & Plugin status:** checks `systemctl is-active minecraft.service`, queries `BlockPanel` `/api/metrics` and `/api/stop/schedule` on `127.0.0.1:8766` (returns TPS, MSPT, online/max players, Geyser/Floodgate enabled status, world name).
  - **Scheduled stop / scheduled sleep (`POST /api/stop/schedule`, `POST /api/stop/cancel`, `GET /api/stop/schedule`):**
    - Accepts `{ "delaySeconds": 30 | 60 | 300, "sleepEc2": true | false }` (defaults to `sleepEc2: true` so scheduled stops save AWS credits unless maintenance is requested).
    - Delegates the in-game countdown announcements and `Bukkit.shutdown()` to `BlockPanel` `/api/stop/schedule`.
    - When `sleepEc2` is `true`, a background coordinator thread waits for the countdown plus clean `minecraft.service` exit (up to `delaySeconds + 90s`), and then executes `sudo -n /sbin/poweroff`.
    - `POST /api/stop/cancel` cancels both the `BlockPanel` countdown and the pending `sleepEc2` coordinator thread.
    - `GET /api/stop/schedule` returns `{ scheduled, remainingSeconds, sleepEc2 }`.
  - **Graceful immediate sleep (`POST /api/sleep`):** launches a background thread that:
    1. If Paper API is reachable, sends `/api/stop` (graceful `Bukkit.shutdown()` saving all chunks/players); else runs `sudo -n systemctl stop minecraft.service`.
    2. Waits up to 90s for `minecraft.service` to become `inactive`.
    3. Only if cleanly stopped, runs `sudo -n /sbin/poweroff`. If Paper fails to stop cleanly, records an error and does **not** hard-kill power so the world is never corrupted.
  - **Auto-stop coordination & maintenance mode (`POST /api/maintenance`, `GET /api/autostop-state`):**
    - Records timestamp of the last authenticated non-polling write/action from the web panel (`lastActivityAt`).
    - Supports toggling `maintenanceMode` (with a mandatory auto-expiry cap of **2 hours** so an admin cannot accidentally leave EC2 running overnight during `Chunky` pre-generation or map upload).
    - Exposes `GET /api/autostop-state` (localhost-only) used by `mc-autostop.timer` to read `{ onlinePlayers, pluginReady, minecraftActive, maintenanceActive, secondsSinceWebActivity, scheduledStopActive }`.
  - **Plugin lifecycle:**
    - `GET /api/plugins`: returns both `pending` (`pending-plugins/*.jar`) and `installed` (`plugins/*.jar`, read-only inventory with sizes).
    - `POST /api/plugins/upload`: saves `.jar` to `pending-plugins/`.
    - `DELETE /api/plugins/<filename>`: deletes a file from `pending-plugins/`.
    - `POST /api/plugins/apply`: moves all `pending-plugins/*.jar` into `plugins/` (only permitted when `minecraft.service` is stopped, OR with `{ "restart": true }` which stops `minecraft.service`, moves jars, and starts `minecraft.service`).
  - **Log viewer (`GET /api/logs?lines=150&level=all|warn`):** reads the tail of `<MC_ROOT>/logs/latest.log` (max 64 KB), optionally filters for `WARN`/`ERROR`, strips ANSI codes.
  - **Proxy:** forwards player, role, mode, keep-inventory, add, and chunks requests to `BlockPanel` (`127.0.0.1:8766`) with `Authorization: Bearer <PLUGIN_API_TOKEN>`.

### 6.4 Paper Plugin (`BlockPanel/`)
- **Build system:** add `BlockPanel/build.gradle`, `BlockPanel/settings.gradle`, `BlockPanel/gradle.properties` using Paper API (`io.papermc.paper:paper-api`) and Java 25 toolchain (with clear fallback/notes if building locally on JDK 21 vs JDK 25 on AWS).
- **Default `BlockPanel/src/main/resources/config.yml`:**
  ```yaml
  panel:
    bind: "127.0.0.1"
    port: 8766
    token: "" # Can also be provided via BLOCKPANEL_API_TOKEN env var
    expose-seed: false
  ```
- **Security & Bug Fixes in `BlockPanel.java`:**
  - Refuse to start HTTP listener if both `panel.token` and `BLOCKPANEL_API_TOKEN` are blank (logs a clear warning instead of running with an empty password).
  - Remove `/api/login` (which previously echoed the password as token) and remove static `panel/*` resource serving (single source of truth is `web/`). Delete duplicate `BlockPanel/src/main/resources/panel/`.
  - Enforce 64 KB max request body in `readBody` (returns `413`).
  - Bind strictly to `127.0.0.1:8766` by default.
  - Fix `setChunkSettings` to also persist `view-distance` and `simulation-distance` to `server.properties` (matching `PanelHost` behavior so values survive restarts without external properties sync).
  - Remove unused Playit/Geyser `setBedrockAdvertisement` endpoint (not needed on AWS with direct DuckDNS + `19132/udp`).
  - Enhance `/api/players`: include `"bedrock": true/false` (detected via `op.getName().startsWith(".")` or Floodgate UUID prefix `00000000-0000-0000-`), proper JSON escaping, and safe UUID/name validation preserving `.`-prefixed Bedrock names.
  - Add `GET /api/metrics`: returns `{ "online", "maxPlayers", "tps": [1m, 5m, 15m], "mspt", "world", "geyser": bool, "floodgate": bool, "seed": optional }`.
  - Keep graceful shutdown timer (`30s / 1m / 5m`) with chat announcements and cancellation.

### 6.5 Frontend Redesign (`web/`: Anti-AI-Slop Operational Console)

**Design Direction — Utilitarian Server Console:**
- **Palette:** deep neutral charcoal canvas (`#111315`), raised surface (`#181b1f`), subtle hairline borders (`#272c33`), crisp primary text (`#eef1f4`), readable secondary text (`#98a1ac`), functional status tones only: sage-green (`#3fb96d`) for Online, amber (`#e0a44b`) for Booting/Warning, terracotta-red (`#e06c65`) for Stop/OOM Risk, cool slate-blue (`#6ba3d6`) for Bedrock badge. Zero neon-lime gradients, zero 4-color icon boxes, zero glowing `box-shadow` dots.
- **Typography:** system UI sans-serif at **`14px` body** (never `8–10px`), `tabular-nums` monospace (`ui-monospace`) for all metrics, ports, timestamps, and addresses.
- **Layout:**
  - **Password Lock View:** centered, calm card on clean backdrop — title, single password input (`autofocus`, show/hide toggle), submit button, inline error / rate-limit countdown. No username input, no cluttered marketing copy.
  - **Main Shell:** top operational bar (brand mark + server state pill + single primary power action + Logout) + clean 4-tab navigation (`Обзор`, `Игроки`, `Сервер и плагины`, `Журнал`) — responsive on both desktop and mobile without hiding navigation items.
  - **Tab 1 — Обзор (Overview):**
    - **Connection Strip:** two crisp copy-in-1-click rows side by side:
      - **ПК (Java Edition):** `<duckdns>:25565` + кнопка «Копировать»
      - **Телефон (Bedrock Edition):** адрес `<duckdns>`, порт `19132` + кнопки копирования + статус `Geyser + Floodgate` (Активен / Не найден)
    - **Power & Wake Control (explicit handling of all 4 states):**
      1. **EC2 `stopped`:** `Сервер спит · расход $0.00/ч` + кнопка **«Разбудить сервер (~60 сек)»**.
      2. **Waking (`pending` / `ec2_booting` / Paper starting):** 3-step live progress indicator (`1. Запуск AWS EC2 → 2. Подключение к серверу → 3. Запуск Paper`).
      3. **EC2 `running` + Paper `stopped` (maintenance/crash state):** clear notice `EC2 работает, но Paper остановлен` + кнопки **«Запустить Paper»** (`POST /api/server/start-mc`) и **«Усыпить EC2 ($0/ч)»** (`POST /api/server/sleep`), while plugin apply and log viewing remain available.
      4. **EC2 `running` + Paper `online`:** active scheduled-stop banner (if set, showing whether EC2 will also sleep) + compact controls (`Запланировать стоп: 30с / 1м / 5м` with checkbox «Усыпить EC2 после остановки» enabled by default, `Усыпить сервер сейчас`, and `Режим обслуживания (2 ч)` toggle for Chunky/maintenance).
    - **System Vitals (clean horizontal meter bars, not pastel cards):**
      - RAM (`X.X / 7.6 ГБ`) + Swap (`X.X / 2.0 ГБ`) — turns amber >80%, red >90%
      - Диск (`X.X / 24 ГБ`, отдельно указан вес папки `world/`)
      - Производительность (`TPS` + `CPU load` + `Онлайн X / Y`)
  - **Tab 2 — Игроки (Players):**
    - Toolbar: segmented filter (`Все / В сети / Не в сети`) + search input (`Ctrl+K`) + `Добавить игрока` button.
    - Clean table: Player (name + `PC` / `Bedrock` pill), Status, Gamemode select, `Сохранять вещи` toggle, Role select (`Игрок / Модератор / Администратор` with confirm on Admin), Last seen. No dead filter button, no fake `[1]` pagination.
  - **Tab 3 — Сервер и плагины (Server & Plugins):**
    - **Прогрузка чанков:** View Distance (`2–32`, recommended `8`) + Simulation Distance (`2–12`, recommended `6`) with concise note about AWS RAM & 100 GB traffic cap.
    - **Плагины (.jar):** drag-and-drop / file picker (up to 100 MB, `.jar` validation), list of pending plugins with delete button and **«Применить с перезапуском Paper»** (or **«Применить»** when Paper is already stopped), plus read-only list of currently installed plugins (highlights `Geyser-Spigot`, `floodgate`, `Chunky`, `BlockPanel`).
    - **Мир:** active world name (`world`), disk footprint, and optional external map button (only shown if `SEED_MAP_URL` is configured).
  - **Tab 4 — Журнал (Logs):**
    - Read-only monospace log viewer (`latest.log`, last 150 lines) with filter (`Все` / `Только WARN/ERROR`) and refresh button.
- **Code quality:** readable, well-formatted ES modules / clean JS + structured CSS custom properties (no minified one-liners).

### 6.6 AWS Deployment Package (`deploy/aws/`)
- `deploy/aws/Caddyfile`: reverse proxy for `{$DUCKDNS_DOMAIN}` → `127.0.0.1:8765`, checking `header X-Panel-Secret {$AGENT_SHARED_SECRET}` and returning `403` on mismatch.
- `deploy/aws/systemd/`:
  - `minecraft.service`: runs Paper 26.3 in `/home/ubuntu/mc` with `-Xms5G -Xmx5G` + Aikar G1GC flags, graceful stop via `BlockPanel` `/api/stop`, auto-restart on crash.
  - `panel-agent.service`: runs `/usr/bin/python3 /opt/blockpanel/panel_agent.py` with `EnvironmentFile=/etc/blockpanel/agent.env`.
  - `ddns-update.service`: updates DuckDNS on boot before Caddy starts.
  - `mc-autostop.service` & `mc-autostop.timer` (runs every 5 minutes) + `deploy/aws/mc-autostop.sh`:
    - Queries `panel_agent.py` (`GET http://127.0.0.1:8765/api/autostop-state`) and checks EC2 uptime + active SSH sessions (`who` / `ss` on port 22).
    - Resets the idle counter if **any** of the following holds: uptime < 10 min, active SSH session, `maintenanceActive == true`, web-panel activity within last 10 min, `onlinePlayers > 0`, or `scheduledStopActive == true`.
    - Otherwise increments a persisted idle streak (`/run/blockpanel/idle-count`). When the idle streak reaches **20 minutes** (even if Paper crashed or was left stopped outside maintenance mode), ensures `minecraft.service` is cleanly stopped and runs `poweroff` so AWS credits can never leak overnight.
- `deploy/aws/sudoers-blockpanel`: minimal `sudoers.d` rule allowing the service user passwordless `systemctl start/stop/restart minecraft.service` and `/sbin/poweroff` only.
- `deploy/aws/DEPLOY_AWS.md`: concise, step-by-step runbook covering:
  1. 2 GB swap + `vm.swappiness=10`
  2. `ufw` + AWS Security Group (`22/tcp`, `25565/tcp`, `19132/udp`, `443/tcp`, `80/tcp`)
  3. Uploading the **prebuilt spawn world** (`scp` / `rsync` into `/home/ubuntu/mc/world`, checking `level.dat` and spawn coords, setting `worldborder` + `Chunky` centered on the spawn)
  4. Installing **Geyser-Spigot + Floodgate** (`auth-type: floodgate`, `port: 19132`, compatibility with `online-mode=false` + AuthMe/LibreLogin)
  5. Deploying `BlockPanel.jar`, `panel-agent.service`, `Caddyfile`, `mc-autostop.timer`, AWS Lambda + IAM policy, and Cloudflare Pages secrets.

---

## 7. Verification Strategy

1. **Cloudflare Pages Functions tests (`tests/functions.test.mjs`, Node built-in `node:test`):**
   - Password-only login success/failure, PBKDF2 hash verification, signed cookie tamper rejection, cookie expiry, logout clearing.
   - Rate limiter triggering `429` after 5 failed attempts and resetting on success.
   - CSRF `Origin` mismatch rejection on `POST`.
   - Overview/wake/sleep orchestration with mocked Lambda & AWS agent (covering `stopped`, `pending`, `ec2_booting`, `running + paper stopped`, `running + paper online`, `503` offline states).
   - Streaming `.jar` upload pass-through with `X-Panel-Secret` injection.
2. **Python Linux Agent tests (`tests/test_panel_agent.py`, Python `unittest`):**
   - Auth rejection without/with wrong `X-Panel-Secret`.
   - System vitals parsing (`/proc/meminfo`, disk usage, world folder size).
   - Scheduled stop with `sleepEc2: true` vs `false` and cancellation.
   - Maintenance mode toggle & auto-expiry + `/api/autostop-state` calculation.
   - `.jar` upload validation (valid ZIP `.jar`, reject non-ZIP fake `.jar`, reject path traversal, reject >limit), delete, and apply behavior.
   - Log tailing and `WARN/ERROR` filtering.
   - Proxy behavior to a mock Paper plugin HTTP server on localhost.
3. **Paper Plugin compilation & code check:**
   - Verify `BlockPanel` compiles cleanly against Paper API and verify `config.yml` + `plugin.yml` validity.
4. **UI visual & functional verification:**
   - Run local dev preview with mock API server and inspect desktop + mobile layouts in the browser (login gate, stopped state, waking state, EC2 running / Paper stopped state, running state across all 4 tabs, Bedrock badges, copy buttons, no console errors).

---

## 8. Repository Cleanup & Decisions Made

### Repository Layout & Legacy Cleanup (Our Call)
- **Remove obsolete Windows-only files** (still recoverable from git history at `afa8b24`):
  - `panel-ui/` (replaced by `web/` as single source of truth)
  - `BlockPanel/src/main/resources/panel/` (duplicate UI removed)
  - `BlockPanel/src/host/` (`PanelHost.java` replaced by `aws-agent/panel_agent.py`)
  - `BlockPanel/tests/*.ps1` (Windows Pester tests replaced by cross-platform `tests/`)
- **Keep `BlockPanel/FabricBridge/` untouched** in git as archived legacy code (not wired into the AWS panel or UI).
- Update `README.md` and `.gitignore` to reflect the AWS architecture.

### Other Calls Made (for user to confirm or override)
- **Cloudflare Pages (`*.pages.dev`) instead of Vercel Hobby:** chosen specifically because Cloudflare Pages Free supports **100 MB** request bodies (needed to upload `Geyser-Spigot.jar` ~15–20 MB and other plugins), whereas Vercel Hobby hard-caps Serverless Function bodies at **4.5 MB**.
- **Scheduled stop defaults to full sleep (`sleepEc2: true`):** optional checkbox allows stopping Paper only while keeping EC2 running for maintenance; UI explicitly supports the `EC2 running · Paper stopped` state with `Запустить Paper` and `Усыпить EC2`.
- **Auto-stop fail-safe with 2-hour Maintenance Mode:** prevents `mc-autostop` from killing EC2 during `Chunky` pre-generation, map upload, or active web-panel maintenance, while still powering off EC2 after 20 minutes if Paper crashes unattended.
- **Read-only log viewer (`Журнал`) included; interactive RCON/shell excluded:** fast troubleshooting for Paper/Geyser/Chunky without exposing remote shell execution.
- **In-game auth remains in Paper (`AuthMe`/`LibreLogin`):** panel manages gamemode, `keepInventory`, roles (`Игрок/Модератор/Администратор`), and pre-adding players (including `.`-prefixed Bedrock accounts).

### Left to the Builder
- Exact CSS spacing/animation details and icon SVGs within the utilitarian Nordic Slate visual system.
- Internal helper decomposition of `functions/api/[[path]].js`, `aws-agent/panel_agent.py`, and `web/app.js`.
- Specific Gradle Paper API artifact version pin matching Paper 26.3 / Java 25 availability.
