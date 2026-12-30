# BlockPanel AWS Adaptation & Anti-AI-Slop Redesign Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Adapt `minecraft-server-panel` (`BlockPanel`) into a 24/7 free-hosted Cloudflare Pages admin panel for a Paper 26.3 (`m7i-flex.large`) AWS Free Tier server with `$0/hr` sleep/wake via AWS Lambda, mandatory Java + Bedrock (`Geyser` + `Floodgate`) crossplay, prebuilt spawn world preservation, password-only PBKDF2 authentication, and an anti-AI-slop utilitarian console UI.

**Architecture:** Cloudflare Pages (`web/` + `functions/api/[[path]].js`) terminates public HTTPS, enforces password-only login with signed `HttpOnly` cookies and rate limiting, calls AWS Lambda (`deploy/lambda/ec2_controller.py`) to describe/start/force-stop EC2 while sleeping, and proxies live requests with `X-Panel-Secret` through Caddy (`https://<name>.duckdns.org:443`) to a zero-dependency Python 3 agent (`aws-agent/panel_agent.py`, ~15–20 MB RAM) managing `systemd`, metrics, plugins, logs, and forwarding in-game calls to `BlockPanel` (`127.0.0.1:8766`).

**Tech Stack:** Paper API `1.21.11-R0.1-SNAPSHOT` (Java 21 release target running natively on Paper 26.3 / Java 25, Gradle 8.8), Python 3.12 stdlib (`panel_agent.py` + `ec2_controller.py`), Cloudflare Pages Functions (Web Crypto + Fetch API, Node 22 tests), Vanilla HTML/CSS/JS (Modern Web Guidance patterns).

**Spec:** [docs/superpowers/specs/2026-12-30-aws-panel-redesign-design.md](../specs/2026-12-30-aws-panel-redesign-design.md)

## Global Constraints

- Hosting payload limit: Cloudflare Pages Free (`100 MB` request body limit) for streaming `.jar` uploads (`Geyser-Spigot.jar` ~15–20 MB).
- AWS RAM budget: `7.6 GiB` total (`-Xms5G -Xmx5G` + `2 GB` `/swapfile`); no second JVM on EC2; `panel_agent.py` + `caddy` overhead < ~50 MB combined.
- Crossplay ports & auth: Java `25565/tcp`, Bedrock `19132/udp` via Geyser-Spigot + Floodgate (`auth-type: floodgate`), preserving `.`-prefixed Bedrock usernames (`^\.?[A-Za-z0-9_]{3,16}$`) and Floodgate UUIDs (`00000000-0000-0000-`).
- Secrets & network isolation: refuse to run `BlockPanel` HTTP API when `BLOCKPANEL_API_TOKEN` / `panel.token` is blank; refuse to run `panel_agent.py` when `AGENT_SHARED_SECRET` is blank; bind plugin strictly to `127.0.0.1:8766` and agent to `127.0.0.1:8765`.
- Login security: single password-only field (no username), PBKDF2-SHA256 hash, signed `HttpOnly; SameSite=Lax` cookie (`Secure` on HTTPS), 5 failed attempts / 15 min IP rate limit (`429`), CSRF `Origin`/`Referer` verification on `POST`/`DELETE`.
- Prebuilt spawn world: never hardcode old seed; preserve `/home/ubuntu/mc/world`; optional seed map link only when `SEED_MAP_URL` is configured.
- Legacy cleanup: remove `panel-ui/`, `BlockPanel/src/main/resources/panel/`, `BlockPanel/src/host/`, `BlockPanel/tests/`; leave `BlockPanel/FabricBridge/` untouched.

## Review Focus

- Empty/unset secrets (`panel.token`, `AGENT_SHARED_SECRET`, `LAMBDA_SECRET`) failing closed instead of accepting `"Bearer "` or empty headers.
- Invalid or disguised `.jar` uploads (non-ZIP payload, path-traversal filenames `../evil.jar`, oversized >100 MB) rejecting cleanly without leaving temp files or touching `plugins/`.
- Scheduled stop cancellation (`POST /api/stop/cancel`) aborting both the Paper countdown and the `panel_agent.py` `sleepEc2` background poweroff thread so EC2 never shuts down unexpectedly.
- Pre-added Bedrock players (`.AlexPhone`) before first join migrating cleanly from `pending-.alexphone` to Floodgate UUID without losing role, gamemode, or `keepInventory`.
- Unreachable agent while EC2 transitions `running` → Caddy booting returning `200` with `bootPhase: "ec2_booting"` instead of erroring out with `502`.

---

### Task 1: Paper Plugin (`BlockPanel`) Gradle Build, Hardening & Crossplay Support

**Files:**
- Create: `BlockPanel/settings.gradle`, `BlockPanel/gradle.properties`, `BlockPanel/build.gradle`, `BlockPanel/src/main/resources/config.yml`, `BlockPanel/src/main/java/ru/block/panel/PanelProtocol.java`, `BlockPanel/src/test/java/ru/block/panel/PanelProtocolTest.java`
- Modify: `BlockPanel/src/main/resources/plugin.yml`, `BlockPanel/src/main/java/ru/block/panel/BlockPanel.java`

**Interfaces:**
- Produces: `BlockPanel/build/libs/BlockPanel-2.0.0.jar`; localhost API on `127.0.0.1:8766` (`/api/metrics`, `/api/players`, `/api/role`, `/api/mode`, `/api/keep-inventory`, `/api/add`, `/api/settings/chunks`, `/api/stop/schedule`, `/api/stop/cancel`, `/api/stop`).

- [ ] **Step 1:** Configure Gradle build (`paper-api:1.21.11-R0.1-SNAPSHOT`, JUnit 5, `options.release = 21`), `config.yml`, and updated `plugin.yml`.
- [ ] **Step 2 (RED):** Write `PanelProtocolTest.java` covering `isAuthorizedHeader`, `readBoundedBody`, `isValidPlayerName`, `isBedrockPlayer`, `escapeJson`/JSON extractors, and `updateServerPropertiesChunks`; run `gradle -p BlockPanel test` and verify failure.
- [ ] **Step 3 (GREEN):** Implement `PanelProtocol.java` and refactor `BlockPanel.java` (remove `/api/login`, static assets, `setBedrockAdvertisement`; add blank-token guard, 64 KB body cap, `/api/metrics`, Bedrock detection, pending player storage, and `server.properties` chunk persistence).
- [ ] **Step 4:** Run `gradle -p BlockPanel test jar` and verify all tests pass and JAR builds.
- [ ] **Step 5:** Commit Task 1.

### Task 2: AWS Lambda Controller & Python Linux Agent (`aws-agent/panel_agent.py`)

**Files:**
- Create: `deploy/lambda/ec2_controller.py`, `deploy/lambda/iam-policy.json`, `aws-agent/panel_agent.py`, `tests/test_ec2_controller.py`, `tests/test_panel_agent.py`

**Interfaces:**
- Produces: Lambda `lambda_handler(event, context, ec2_client=None)`; Python agent HTTP API on `127.0.0.1:8765` (`/api/status`, `/api/start`, `/api/sleep`, `/api/stop/schedule`, `/api/stop/cancel`, `/api/maintenance`, `/api/autostop-state`, `/api/settings/chunks`, `/api/plugins`, `/api/plugins/upload`, `/api/plugins/<name>`, `/api/plugins/apply`, `/api/logs`, plus player proxy routes).

- [ ] **Step 1 (RED):** Write `tests/test_ec2_controller.py` and `tests/test_panel_agent.py` covering auth rejection, empty secrets, `/proc/meminfo` parsing, ZIP `.jar` upload validation/path traversal/413/cleanup, delete/apply (stopped vs `409` vs `restart=true`), scheduled sleep + cancel, maintenance 2h cap + `/api/autostop-state`, ANSI-stripped log filtering, and plugin proxy. Run `python3 -m unittest discover -s tests -v` and confirm RED.
- [ ] **Step 2 (GREEN):** Implement `deploy/lambda/ec2_controller.py`, `deploy/lambda/iam-policy.json`, and `aws-agent/panel_agent.py`.
- [ ] **Step 3:** Run `python3 -m unittest discover -s tests -v` and confirm GREEN.
- [ ] **Step 4:** Commit Task 2.

### Task 3: Cloudflare Pages Functions Proxy & Password Hash CLI

**Files:**
- Create: `scripts/hash_password.mjs`, `functions/api/[[path]].js`, `tests/functions.test.mjs`

**Interfaces:**
- Consumes: Lambda Function URL & `panel_agent.py` HTTP API.
- Produces: `hashPassword()`, `onRequest(context)`, `resetRateLimiterForTests()`.

- [ ] **Step 1 (RED):** Write `tests/functions.test.mjs` covering PBKDF2 login success/failure, forged/expired cookie rejection, CSRF `403`, rate limit `429` after 5 failures + reset on success, all `bootPhase` transitions (including `ec2_booting` returning `200`), wake `409` while stopping, and streaming binary `.jar` upload forwarding `X-Panel-Secret`. Run `node --test tests/functions.test.mjs` and confirm RED.
- [ ] **Step 2 (GREEN):** Implement `scripts/hash_password.mjs` and `functions/api/[[path]].js`.
- [ ] **Step 3:** Run `node --test tests/functions.test.mjs` and confirm GREEN.
- [ ] **Step 4:** Commit Task 3.

### Task 4: Anti-AI-Slop Frontend (`web/`) & Local E2E Preview Server

**Files:**
- Create: `web/styles.css`, `web/index.html`, `web/app.js`, `scripts/dev_preview.mjs`, `tests/e2e_preview.test.mjs`

**Interfaces:**
- Consumes: `/api/*` endpoints from `functions/api/[[path]].js`.
- Produces: Responsive single-page engineering console (`Обзор`, `Игроки`, `Сервер и плагины`, `Журнал`) and local preview server on `http://127.0.0.1:8788`.

- [ ] **Step 1 (RED):** Write `tests/e2e_preview.test.mjs` verifying real preview server (`dev_preview.mjs` spawning `panel_agent.py` + mock Paper + mock Lambda) handles static assets, login, overview, sleep → stopped → wake → online, Bedrock player creation, chunk update, and log retrieval. Confirm RED.
- [ ] **Step 2 (GREEN):** Implement `web/styles.css`, `web/index.html`, `web/app.js` (applying Modern Web Guidance rules for `autofill-sign-in-form`, `tabs`, `responsive-table`, `dialog`, `form-factor-adaptation`), and `scripts/dev_preview.mjs`.
- [ ] **Step 3:** Run `node --test tests/*.test.mjs` and verify GREEN.
- [ ] **Step 4:** Commit Task 4.

### Task 5: AWS Free Tier Deployment Package & Documentation

**Files:**
- Create: `wrangler.toml`, `deploy/aws/Caddyfile`, `deploy/aws/agent.env.example`, `deploy/aws/sudoers-blockpanel`, `deploy/aws/mc-autostop.sh`, `deploy/aws/systemd/minecraft.service`, `deploy/aws/systemd/panel-agent.service`, `deploy/aws/systemd/ddns-update.service`, `deploy/aws/systemd/mc-autostop.service`, `deploy/aws/systemd/mc-autostop.timer`, `deploy/aws/DEPLOY_AWS.md`
- Modify: `.gitignore`, `README.md`

- [ ] **Step 1:** Create all AWS deployment configs, `mc-autostop.sh`, `DEPLOY_AWS.md` (covering swap, ufw/SG including `19132/udp`, custom spawn world upload + Chunky, Geyser/Floodgate + AuthMe/LibreLogin, Lambda, Caddy, Cloudflare Pages secrets).
- [ ] **Step 2:** Update `.gitignore` and rewrite `README.md` in Russian.
- [ ] **Step 3:** Verify `bash -n deploy/aws/mc-autostop.sh` exits `0`.
- [ ] **Step 4:** Commit Task 5.

### Task 6: Browser Verification, Widget Artifact, Whole-Branch Review & Final Verification

- [ ] **Step 1:** Start `node scripts/dev_preview.mjs` daemon (`IsDaemon: true`) on `http://localhost:8788`.
- [ ] **Step 2:** Run `browser` subagent verification across desktop and mobile (`375x812`) viewports (all states and tabs, zero console errors); fix any defect found.
- [ ] **Step 3:** Create `BlockPanel AWS Preview.url.json` and inline `aws_cost_ram_widget.html` (`generative_ui`).
- [ ] **Step 4:** Dispatch `research` subagent for whole-branch review (`git diff main...HEAD`) against the spec; fix any Critical/Important findings via TDD.
- [ ] **Step 5:** Run fresh final verification (`gradle -p BlockPanel test jar`, `python3 -m unittest discover -s tests -v`, `node --test tests/*.test.mjs`, `bash -n deploy/aws/mc-autostop.sh`, `git status -sb`).
