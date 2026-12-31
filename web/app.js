const state = {
  authenticated: false,
  activeTab: 'overview',
  overview: null,
  guestStatus: null,
  players: [],
  whitelistEnabled: null,
  playerFilter: 'all',
  cmdRole: 'all',
  logLevel: 'all',
  pollTimer: null,
  guestPollTimer: null,
  stopCountdownAt: 0,
  stopSleepEc2: false,
  toastTimer: null,
  chunksDirtyLoaded: false,
};

const el = (id) => document.getElementById(id);

function escapeHtml(value) {
  return String(value ?? '').replace(/[&<>"']/g, (ch) => ({
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    '"': '&quot;',
    "'": '&#39;',
  }[ch]));
}

function formatBytes(bytes) {
  if (bytes < 1024) return `${bytes} Б`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} КБ`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} МБ`;
}

function formatGbFromMb(mb) {
  return `${(mb / 1024).toFixed(1)} ГБ`;
}

function formatDuration(seconds) {
  const s = Math.max(0, Math.ceil(seconds));
  if (s >= 60) {
    const mins = Math.floor(s / 60);
    const rem = s % 60;
    return rem ? `${mins} мин ${rem} с` : `${mins} мин`;
  }
  return `${s} с`;
}

function notify(message) {
  const toast = el('toast');
  toast.textContent = message;
  toast.classList.add('show');
  clearTimeout(state.toastTimer);
  state.toastTimer = setTimeout(() => toast.classList.remove('show'), 3600);
}

function showAuthGate(errorText = '') {
  state.authenticated = false;
  state.overview = null;
  state.players = [];
  state.whitelistEnabled = null;
  state.stopCountdownAt = 0;
  state.chunksDirtyLoaded = false;
  clearInterval(state.pollTimer);
  state.pollTimer = null;
  el('playersBody').innerHTML = '';
  el('logOutput').textContent = '';
  el('appShell').hidden = true;
  el('authGate').hidden = false;
  el('loginError').textContent = errorText;
  refreshGuestStatus(true);
  if (!state.guestPollTimer) {
    state.guestPollTimer = setInterval(() => {
      if (!state.authenticated) {
        refreshGuestStatus(true);
      }
    }, 10000);
  }
}

function showAppShell() {
  state.authenticated = true;
  clearInterval(state.guestPollTimer);
  state.guestPollTimer = null;
  el('authGate').hidden = true;
  el('appShell').hidden = false;
  if (!state.pollTimer) {
    state.pollTimer = setInterval(() => {
      if (state.authenticated) {
        refreshOverview(true);
      }
    }, 10000);
  }
}

async function api(path, { method, body } = {}) {
  const opts = {
    method: method || (body !== undefined ? 'POST' : 'GET'),
    credentials: 'same-origin',
    headers: {},
  };
  if (body instanceof FormData) {
    opts.body = body;
  } else if (body !== undefined) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body);
  }

  const resp = await fetch(`/api${path}`, opts);
  let data = {};
  try {
    data = await resp.json();
  } catch {
    data = {};
  }

  if (resp.status === 401 && path !== '/login') {
    showAuthGate('Сессия завершилась. Введите пароль снова.');
    throw new Error('Требуется вход');
  }
  if (!resp.ok || data.error) {
    const err = new Error(data.error || `Ошибка HTTP ${resp.status}`);
    err.status = resp.status;
    throw err;
  }
  return data;
}

function confirmAction({ title, text, acceptLabel = 'Подтвердить', danger = true }) {
  const dialog = el('confirmDialog');
  el('confirmDialogTitle').textContent = title;
  el('confirmDialogText').textContent = text;
  const acceptBtn = el('confirmAcceptBtn');
  acceptBtn.textContent = acceptLabel;
  acceptBtn.className = danger ? 'btn btn-danger' : 'btn btn-primary';

  return new Promise((resolve) => {
    const cleanup = (result) => {
      el('confirmAcceptBtn').removeEventListener('click', onAccept);
      el('confirmCancelBtn').removeEventListener('click', onCancel);
      dialog.removeEventListener('cancel', onCancel);
      if (dialog.open) dialog.close();
      resolve(result);
    };
    const onAccept = () => cleanup(true);
    const onCancel = (e) => {
      if (e) e.preventDefault();
      cleanup(false);
    };
    el('confirmAcceptBtn').addEventListener('click', onAccept);
    el('confirmCancelBtn').addEventListener('click', onCancel);
    dialog.addEventListener('cancel', onCancel);
    dialog.showModal();
  });
}

function selectTab(tabId) {
  state.activeTab = tabId;
  const tabs = Array.from(document.querySelectorAll('[role="tab"]'));
  for (const tab of tabs) {
    const selected = tab.dataset.tab === tabId;
    tab.setAttribute('aria-selected', String(selected));
    tab.tabIndex = selected ? 0 : -1;
    if (selected) {
      tab.scrollIntoView({ block: 'nearest', inline: 'nearest' });
    }
  }
  for (const panel of document.querySelectorAll('[role="tabpanel"]')) {
    panel.hidden = panel.id !== `panel-${tabId}`;
  }
  if (tabId === 'players' && state.overview?.bootPhase === 'online') {
    loadPlayers();
  } else if (tabId === 'server' && state.overview?.agent) {
    loadPlugins();
    loadChunks();
  } else if (tabId === 'commands') {
    renderCommands();
  } else if (tabId === 'logs' && state.overview?.agent) {
    loadLogs();
  }
}

function setMeter(barId, valueId, used, total, formattedText) {
  const bar = el(barId);
  el(valueId).textContent = formattedText;
  const pct = total > 0 ? Math.min(100, Math.round((used / total) * 100)) : 0;
  bar.style.inlineSize = `${pct}%`;
  bar.dataset.tone = pct >= 90 ? 'danger' : pct >= 80 ? 'warn' : 'ok';
}

function updateScheduledStopBanner() {
  const banner = el('scheduledStopBanner');
  if (!state.stopCountdownAt) {
    banner.hidden = true;
    return;
  }
  const left = Math.max(0, Math.ceil((state.stopCountdownAt - Date.now()) / 1000));
  banner.hidden = false;
  el('scheduledStopTitle').textContent = state.stopSleepEc2
    ? 'Запланировано усыпление EC2'
    : 'Запланирована остановка Paper';
  el('scheduledStopText').textContent = state.stopSleepEc2
    ? `Мир сохранится, сервер остановится и AWS EC2 уснёт ($0/ч) через ${formatDuration(left)}.`
    : `Paper сохранит мир и остановится (EC2 останется включён) через ${formatDuration(left)}.`;
}

function renderWhitelistControl() {
  const badge = el('whitelistStatusBadge');
  const hint = el('whitelistHint');
  const input = el('whitelistToggleInput');
  const label = el('whitelistToggleLabel');
  const overviewBadge = el('overviewWhitelistBadge');
  const agentReachable = Boolean(state.overview?.agent);
  const phase = state.overview?.bootPhase || 'unknown';
  const enabled = state.whitelistEnabled;

  if (!agentReachable) {
    badge.textContent = phase === 'sleeping' ? 'Сервер спит' : 'Нет связи';
    badge.dataset.tone = 'muted';
    input.checked = false;
    input.disabled = true;
    label.textContent = 'Недоступно';
    hint.textContent = phase === 'sleeping'
      ? 'Разбудите сервер, чтобы включать или выключать вход по белому списку.'
      : 'Ожидание подключения к агенту сервера…';
    overviewBadge.hidden = true;
    return;
  }

  if (typeof enabled !== 'boolean') {
    badge.textContent = 'Нужно обновление EC2';
    badge.dataset.tone = 'warn';
    input.checked = false;
    input.disabled = true;
    label.textContent = 'Обновите плагин';
    hint.textContent = 'Обновите BlockPanel 2.1.0 и panel_agent.py на сервере AWS EC2, чтобы управлять входом по списку из панели.';
    overviewBadge.hidden = true;
    return;
  }

  input.checked = enabled;
  input.disabled = false;
  label.textContent = enabled ? 'Включён' : 'Выключен';
  badge.textContent = enabled ? 'Вход по списку: ВКЛ' : 'Свободный вход';
  badge.dataset.tone = enabled ? 'ok' : 'warn';
  hint.textContent = enabled
    ? 'Играть могут только игроки со статусом «В списке» (и администраторы). Игроков «Не в списке» можно добавить одной кнопкой ниже.'
    : 'Вход открыт для всех. Все, кто зашёл без добавления, помечены как «Не в списке» — добавьте нужных перед включением.';

  overviewBadge.hidden = false;
  overviewBadge.textContent = enabled ? 'Вход по списку: ВКЛ' : 'Вход по списку: ВЫКЛ';
  overviewBadge.dataset.tone = enabled ? 'ok' : 'warn';
}

function renderOverview(ov) {
  state.overview = ov;
  const phase = ov.bootPhase || 'unknown';
  const agent = ov.agent;
  const host = ov.publicHost || 'server.duckdns.org';
  const javaPort = ov.javaPort || 25565;
  const bedrockPort = ov.bedrockPort || 19132;

  const wl = typeof agent?.paper?.whitelistEnabled === 'boolean'
    ? agent.paper.whitelistEnabled
    : typeof agent?.whitelistEnabled === 'boolean'
      ? agent.whitelistEnabled
      : null;
  state.whitelistEnabled = wl;
  renderWhitelistControl();

  // Header status badge
  const badge = el('headerStatusBadge');
  const statusMap = {
    sleeping: { text: 'Спит · $0/ч', tone: 'muted' },
    ec2_starting: { text: 'Запуск EC2…', tone: 'warn' },
    ec2_booting: { text: 'Подключение…', tone: 'warn' },
    paper_starting: { text: 'Старт Paper…', tone: 'warn' },
    paper_stopped: { text: 'Paper остановлен', tone: 'warn' },
    stopping: { text: 'Выключение…', tone: 'warn' },
    online: { text: 'Онлайн', tone: 'ok' },
    unknown: { text: 'Нет связи', tone: 'danger' },
  };
  const badgeInfo = statusMap[phase] || statusMap.unknown;
  badge.textContent = badgeInfo.text;
  badge.dataset.tone = badgeInfo.tone;

  // Maintenance badge
  const maintActive = Boolean(agent?.maintenanceActive);
  const maintBadge = el('headerMaintenanceBadge');
  maintBadge.hidden = !maintActive;
  if (maintActive) {
    const mins = Math.max(1, Math.ceil((agent.maintenanceRemainingSeconds || 0) / 60));
    maintBadge.textContent = `Обслуживание · ${mins} мин`;
  }

  // Operation error banner
  const errBanner = el('operationErrorBanner');
  const errText = agent?.operationError || ov.lambdaError || '';
  errBanner.hidden = !errText;
  el('operationErrorText').textContent = errText;

  // Scheduled stop banner
  const sched = agent?.scheduledStop;
  if (sched?.scheduled && sched.remainingSeconds > 0) {
    state.stopCountdownAt = Date.now() + sched.remainingSeconds * 1000;
    state.stopSleepEc2 = Boolean(sched.sleepEc2);
  } else {
    state.stopCountdownAt = 0;
  }
  updateScheduledStopBanner();

  // Lifecycle copy & buttons
  const summaryMap = {
    sleeping: 'Инстанс AWS EC2 остановлен. Оплата за вычисления и IPv4 не списывается ($0.00/ч).',
    ec2_starting: 'AWS запускает виртуальную машину m7i-flex.large. Обычно это занимает 15–25 секунд.',
    ec2_booting: 'EC2 работает. Ожидается обновление DuckDNS, запуск Caddy HTTPS и агента управления.',
    paper_starting: 'Агент на связи. Paper 26.3 загружает готовый мир и плагины Geyser + Floodgate.',
    paper_stopped: 'EC2 включён, но Paper сейчас остановлен. Можно применить плагины, запустить Paper или усыпить EC2.',
    stopping: 'Сохранение мира и безопасное завершение работы сервера…',
    online: `Сервер готов к игре (мир: ${agent?.world?.name || 'world'}). При простое без игроков EC2 уснёт через 20 мин.`,
    unknown: 'Не удалось определить состояние EC2. Проверьте настройки AWS Lambda.',
  };
  el('lifecycleSummary').textContent = summaryMap[phase] || summaryMap.unknown;

  el('wakeServerBtn').hidden = !(phase === 'sleeping');
  el('startPaperBtn').hidden = !(phase === 'paper_stopped');
  el('openStopDialogBtn').hidden = !(phase === 'online');
  el('toggleMaintenanceBtn').hidden = !(phase === 'online' || phase === 'paper_stopped');
  el('toggleMaintenanceBtn').textContent = maintActive
    ? 'Выключить обслуживание'
    : 'Режим обслуживания (2 ч)';
  el('sleepNowBtn').hidden = !(phase === 'online' || phase === 'paper_stopped');

  // 3-step boot rail
  const showRail = ['ec2_starting', 'ec2_booting', 'paper_starting'].includes(phase);
  el('bootRail').hidden = !showRail;
  if (showRail) {
    el('bootStep1').dataset.state = phase === 'ec2_starting' ? 'active' : 'done';
    el('bootStep2').dataset.state = phase === 'ec2_booting' ? 'active' : phase === 'paper_starting' ? 'done' : 'pending';
    el('bootStep3').dataset.state = phase === 'paper_starting' ? 'active' : 'pending';
  }

  // Connection strip (Java + Bedrock)
  el('javaAddressValue').textContent = `${host}:${javaPort}`;
  el('bedrockHostValue').textContent = host;
  el('bedrockPortValue').textContent = String(bedrockPort);

  const cpBadge = el('crossplayBadge');
  if (phase === 'online' && agent?.paper) {
    if (agent.paper.geyser && agent.paper.floodgate) {
      cpBadge.textContent = 'Geyser + Floodgate активны';
      cpBadge.dataset.tone = 'bedrock';
    } else {
      const missing = [
        !agent.paper.geyser ? 'Geyser-Spigot' : '',
        !agent.paper.floodgate ? 'floodgate' : '',
      ].filter(Boolean).join(', ');
      cpBadge.textContent = `Не активны: ${missing}`;
      cpBadge.dataset.tone = 'warn';
    }
  } else if (phase === 'sleeping') {
    cpBadge.textContent = 'Сервер спит';
    cpBadge.dataset.tone = 'muted';
  } else {
    cpBadge.textContent = 'Ожидание запуска Paper';
    cpBadge.dataset.tone = 'muted';
  }

  // Seed map link (optional, only if env configured with safe http/https scheme)
  const seedWrap = el('seedMapLinkWrap');
  const safeSeedUrl = /^https?:\/\//i.test(String(ov.seedMapUrl || '').trim())
    ? String(ov.seedMapUrl).trim()
    : '';
  if (safeSeedUrl) {
    seedWrap.hidden = false;
    el('seedMapLink').href = safeSeedUrl;
  } else {
    seedWrap.hidden = true;
  }

  // Vitals
  const sys = agent?.system;
  if (sys) {
    const cores = sys.cpuCores || 2;
    el('vitalsNote').textContent = `Uptime EC2: ${formatDuration(sys.uptimeSeconds || 0)} · Ядер: ${cores}`;
    el('cpuLoadLabel').textContent = `CPU Load (${cores} vCPU)`;
    setMeter(
      'ramBar',
      'ramValue',
      sys.ramUsedMb,
      sys.ramTotalMb,
      `${formatGbFromMb(sys.ramUsedMb)} / ${formatGbFromMb(sys.ramTotalMb)}`
    );
    const swapTotal = sys.swapTotalMb || 0;
    if (swapTotal === 0) {
      el('swapValue').textContent = '0 ГБ (не настроен)';
      el('swapBar').style.inlineSize = '100%';
      el('swapBar').dataset.tone = 'danger';
      el('swapHint').textContent = 'Внимание: без swap при пике памяти Linux может убить процесс Java (OOM).';
    } else {
      setMeter(
        'swapBar',
        'swapValue',
        sys.swapUsedMb,
        swapTotal,
        `${formatGbFromMb(sys.swapUsedMb)} / ${formatGbFromMb(swapTotal)}`
      );
      el('swapHint').textContent = 'Страховочный swap подключён.';
    }

    setMeter(
      'diskBar',
      'diskValue',
      sys.diskUsedGb,
      sys.diskTotalGb,
      `${sys.diskUsedGb.toFixed(1)} / ${sys.diskTotalGb.toFixed(1)} ГБ (свободно ${sys.diskFreeGb.toFixed(1)} ГБ)`
    );

    const worldName = agent?.world?.name || 'world';
    const worldMb = agent?.world?.sizeMb ?? 0;
    const worldSizeText = worldMb >= 1024 ? `${(worldMb / 1024).toFixed(2)} ГБ` : `${worldMb.toFixed(1)} МБ`;
    el('worldSizeHint').textContent = `Активный мир (${worldName}): ${worldSizeText}`;
    el('worldNameDetail').textContent = worldName;
    el('worldSizeDetail').textContent = worldSizeText;
    el('cpuLoadValue').textContent = `${sys.cpuLoad1m.toFixed(2)} / ${sys.cpuLoad5m.toFixed(2)}`;
  } else {
    el('vitalsNote').textContent = 'Метрики недоступны, пока AWS EC2 спит или запускается.';
    el('ramValue').textContent = '—';
    el('ramBar').style.inlineSize = '0%';
    el('swapValue').textContent = '—';
    el('swapBar').style.inlineSize = '0%';
    el('diskValue').textContent = '—';
    el('diskBar').style.inlineSize = '0%';
    el('worldSizeHint').textContent = 'Активный мир: —';
    el('cpuLoadValue').textContent = '—';
  }

  if (agent?.paper) {
    const tps = agent.paper.tps || [0, 0, 0];
    el('tpsValue').textContent = `${Number(tps[0]).toFixed(1)} / ${Number(tps[1]).toFixed(1)}`;
    el('msptValue').textContent = `${Number(agent.paper.mspt || 0).toFixed(1)} мс`;
    el('onlineValue').textContent = `${agent.paper.online} / ${agent.paper.maxPlayers}`;
    el('tabPlayersCount').textContent = String(agent.paper.online);
  } else {
    el('tpsValue').textContent = '—';
    el('msptValue').textContent = '—';
    el('onlineValue').textContent = '—';
    el('tabPlayersCount').textContent = '0';
  }

  if (agent?.chunks && !state.chunksDirtyLoaded && !el('chunksForm').matches(':focus-within')) {
    el('viewDistanceInput').value = agent.chunks.viewDistance;
    el('simulationDistanceInput').value = agent.chunks.simulationDistance;
    state.chunksDirtyLoaded = true;
  }

  el('applyPluginsBtn').textContent = phase === 'online'
    ? 'Применить с перезапуском Paper'
    : 'Применить плагины';

  el('lastUpdatedLabel').textContent = `Обновлено: ${new Date().toLocaleTimeString('ru-RU')}`;
}

async function refreshOverview(silent = false) {
  try {
    const ov = await api('/overview');
    renderOverview(ov);
    if (state.activeTab === 'players' && ov.bootPhase === 'online') {
      await loadPlayers(silent);
    } else if (state.activeTab === 'server' && ov.agent) {
      await loadPlugins();
    }
  } catch (err) {
    if (!silent && err.message !== 'Требуется вход') {
      notify(err.message);
    }
  }
}

async function loadPlayers(silent = false) {
  if (state.overview?.bootPhase !== 'online') {
    state.players = [];
    renderPlayers();
    return;
  }
  if (silent && el('playersBody').matches(':focus-within')) {
    return;
  }
  try {
    const data = await api('/players');
    state.players = data.players || [];
    if (typeof data.whitelistEnabled === 'boolean') {
      state.whitelistEnabled = data.whitelistEnabled;
      renderWhitelistControl();
    }
    el('tabPlayersCount').textContent = `${data.online ?? 0}`;
    if (!(silent && el('playersBody').matches(':focus-within'))) {
      renderPlayers();
    }
  } catch (err) {
    if (err.message !== 'Требуется вход') notify(err.message);
  }
}

function renderPlayers() {
  const q = el('playerSearch').value.trim().toLowerCase();
  const onlineCount = state.players.filter((p) => p.online).length;
  const offlineCount = state.players.length - onlineCount;
  const notWhitelistedCount = state.players.filter((p) => p.whitelisted === false).length;
  el('filterAllCount').textContent = String(state.players.length);
  el('filterOnlineCount').textContent = String(onlineCount);
  el('filterNotWhitelistedCount').textContent = String(notWhitelistedCount);
  el('filterOfflineCount').textContent = String(offlineCount);

  const filtered = state.players.filter((p) => {
    if (state.playerFilter === 'online' && !p.online) return false;
    if (state.playerFilter === 'offline' && p.online) return false;
    if (state.playerFilter === 'not_whitelisted' && p.whitelisted !== false) return false;
    if (q && !String(p.name || '').toLowerCase().includes(q)) return false;
    return true;
  });

  const body = el('playersBody');
  el('playersEmpty').hidden = filtered.length > 0;
  body.innerHTML = filtered.map((p) => {
    const platformBadge = p.bedrock
      ? '<span class="status-badge" data-tone="bedrock" data-plain="true">Bedrock</span>'
      : '<span class="status-badge" data-plain="true">Java</span>';
    const shortId = String(p.id || '').startsWith('pending-') ? 'ожидает входа' : String(p.id || '').slice(0, 8);
    let whitelistCell;
    if (p.whitelisted === true) {
      whitelistCell = `
        <div class="whitelist-cell">
          <span class="status-badge" data-tone="ok" data-plain="true">В списке</span>
          <button type="button" class="btn btn-ghost btn-sm" data-wl-action="remove" data-name="${escapeHtml(p.name)}" data-id="${escapeHtml(p.id)}">Убрать</button>
        </div>
      `;
    } else if (p.whitelisted === false) {
      whitelistCell = `
        <div class="whitelist-cell">
          <span class="status-badge" data-tone="warn" data-plain="true">Не в списке</span>
          <button type="button" class="btn btn-primary btn-sm" data-wl-action="add" data-name="${escapeHtml(p.name)}" data-id="${escapeHtml(p.id)}">В список</button>
        </div>
      `;
    } else {
      whitelistCell = '<span class="field-hint">Обновите плагин</span>';
    }
    return `
      <tr>
        <th scope="row">
          <div class="player-name-cell">
            <span>${escapeHtml(p.name)}</span>
            ${platformBadge}
          </div>
          <span class="player-sub">${escapeHtml(shortId)}</span>
        </th>
        <td>
          <span class="status-badge" data-tone="${p.online ? 'ok' : 'muted'}">${p.online ? 'В сети' : 'Оффлайн'}</span>
        </td>
        <td>
          ${whitelistCell}
        </td>
        <td>
          <select class="select-input" data-kind="mode" data-name="${escapeHtml(p.name)}" data-id="${escapeHtml(p.id)}" aria-label="Режим игры для ${escapeHtml(p.name)}">
            ${['Выживание', 'Творческий', 'Приключение', 'Наблюдатель'].map((m) => `<option value="${m}" ${p.mode === m ? 'selected' : ''}>${m}</option>`).join('')}
          </select>
        </td>
        <td>
          <label class="check-label">
            <input type="checkbox" data-kind="keepInventory" data-name="${escapeHtml(p.name)}" data-id="${escapeHtml(p.id)}" ${p.keepInventory ? 'checked' : ''}>
            <span>${p.keepInventory ? 'Вкл' : 'Выкл'}</span>
          </label>
        </td>
        <td>
          <select class="select-input" data-kind="role" data-name="${escapeHtml(p.name)}" data-id="${escapeHtml(p.id)}" aria-label="Роль для ${escapeHtml(p.name)}">
            ${['Игрок', 'Модератор', 'Администратор'].map((r) => `<option value="${r}" ${p.role === r ? 'selected' : ''}>${r}</option>`).join('')}
          </select>
        </td>
        <td class="mono">${escapeHtml(p.seen || '—')}</td>
      </tr>
    `;
  }).join('');
}

async function loadChunks() {
  try {
    const data = await api('/settings/chunks');
    if (!el('chunksForm').matches(':focus-within')) {
      el('viewDistanceInput').value = data.viewDistance;
      el('simulationDistanceInput').value = data.simulationDistance;
    }
  } catch {
    // Non-fatal when EC2 sleeping.
  }
}

function pluginTag(name) {
  const lower = name.toLowerCase();
  if (lower.includes('geyser') || lower.includes('floodgate')) {
    return '<span class="status-badge" data-tone="bedrock" data-plain="true">Кроссплей</span>';
  }
  if (lower.includes('chunky')) {
    return '<span class="status-badge" data-tone="ok" data-plain="true">Чанки</span>';
  }
  if (lower.includes('blockpanel')) {
    return '<span class="status-badge" data-plain="true">Панель</span>';
  }
  return '';
}

async function loadPlugins() {
  try {
    const data = await api('/plugins');
    const pending = data.pending || [];
    const installed = data.installed || [];

    el('applyPluginsBtn').disabled = pending.length === 0;
    el('pendingPluginsList').innerHTML = pending.length
      ? pending.map((f) => `
          <li class="plugin-item">
            <div>
              <div class="plugin-name">${escapeHtml(f.name)}</div>
              <div class="plugin-meta">${formatBytes(f.size)} · ждёт установки</div>
            </div>
            <button type="button" class="btn btn-danger btn-sm" data-delete-plugin="${escapeHtml(f.name)}">Удалить</button>
          </li>
        `).join('')
      : '<li class="field-hint">Очередь пуста.</li>';

    el('installedPluginsList').innerHTML = installed.length
      ? installed.map((f) => `
          <li class="plugin-item">
            <div>
              <div class="plugin-name">${escapeHtml(f.name)}</div>
              <div class="plugin-meta">${formatBytes(f.size)} ${pluginTag(f.name)}</div>
            </div>
          </li>
        `).join('')
      : '<li class="field-hint">В папке plugins пока нет файлов .jar.</li>';
  } catch (err) {
    if (err.message !== 'Требуется вход') {
      el('installedPluginsList').innerHTML = '<li class="field-hint">Список доступен, когда EC2 включён.</li>';
    }
  }
}

async function loadLogs() {
  try {
    const data = await api(`/logs?lines=150&level=${encodeURIComponent(state.logLevel)}`);
    const out = el('logOutput');
    if (!data.exists) {
      out.textContent = 'Файл logs/latest.log ещё не создан.';
    } else if (!data.lines?.length) {
      out.textContent = state.logLevel === 'warn'
        ? 'Строк WARN/ERROR в последних 64 КБ лога не найдено.'
        : 'Лог пуст.';
    } else {
      out.textContent = data.lines.join('\n');
      out.scrollTop = out.scrollHeight;
    }
  } catch (err) {
    if (err.message !== 'Требуется вход') {
      el('logOutput').textContent = `Не удалось загрузить журнал: ${err.message}`;
    }
  }
}

const COMMANDS_CATALOG = [
  {
    group: 'Белый список (ПК Java + Телефон Bedrock)',
    items: [
      {
        role: 'mod',
        cmd: '/fwhitelist add <Xbox_ник>',
        copy: '/fwhitelist add ',
        desc: 'Добавляет игрока с телефона (Bedrock / Floodgate) в белый список сервера.',
        note: 'Важно: пиши Xbox-ник БЕЗ точки в начале (например: /fwhitelist add LaudableGoat202) — Floodgate сам найдёт его Xbox XUID.',
      },
      {
        role: 'mod',
        cmd: '/fwhitelist remove <Xbox_ник>',
        copy: '/fwhitelist remove ',
        desc: 'Удаляет Bedrock-игрока (телефон) из белого списка.',
      },
      {
        role: 'mod',
        cmd: '/whitelist add <ник>',
        copy: '/whitelist add ',
        desc: 'Добавляет игрока с ПК (Java Edition) в белый список.',
      },
      {
        role: 'mod',
        cmd: '/whitelist remove <ник>',
        copy: '/whitelist remove ',
        desc: 'Удаляет игрока с ПК (Java Edition) из белого списка.',
      },
      {
        role: 'mod',
        cmd: '/whitelist list',
        copy: '/whitelist list',
        desc: 'Показывает всех игроков, добавленных в белый список (и Java, и Bedrock).',
      },
      {
        role: 'admin',
        cmd: '/whitelist on | off',
        copy: '/whitelist on',
        desc: 'Включает или выключает проверку белого списка на сервере.',
        note: 'При online-mode=false лучше держать whitelist включённым. Переключатель и кнопки «В список» доступны также во вкладке «Игроки».',
      },
    ],
  },
  {
    group: 'Модерация и игроки',
    items: [
      {
        role: 'mod',
        cmd: '/list',
        copy: '/list',
        desc: 'Показывает список всех игроков, которые сейчас на сервере.',
      },
      {
        role: 'mod',
        cmd: '/kick <ник> [причина]',
        copy: '/kick ',
        desc: 'Отключает игрока с сервера с указанием причины (он сможет зайти снова).',
      },
      {
        role: 'mod',
        cmd: '/ban <ник> [причина]',
        copy: '/ban ',
        desc: 'Навсегда блокирует вход игрока на сервер.',
      },
      {
        role: 'mod',
        cmd: '/pardon <ник>',
        copy: '/pardon ',
        desc: 'Снимает бан с игрока и снова разрешает ему вход.',
      },
      {
        role: 'mod',
        cmd: '/banlist',
        copy: '/banlist',
        desc: 'Показывает список всех забаненных игроков.',
      },
      {
        role: 'mod',
        cmd: '/tp <кого> <к_кому>',
        copy: '/tp ',
        desc: 'Телепортирует одного игрока к другому (или к координатам: /tp <ник> <X> <Y> <Z>).',
      },
      {
        role: 'mod',
        cmd: '/gamemode survival|creative|adventure|spectator <ник>',
        copy: '/gamemode survival ',
        desc: 'Меняет режим игры указанному игроку (выживание, творческий, приключение, наблюдатель).',
      },
      {
        role: 'mod',
        cmd: '/say <сообщение>',
        copy: '/say ',
        desc: 'Отправляет объявление в общий чат от имени сервера (видят все игроки).',
      },
    ],
  },
  {
    group: 'Мир, спавн, время и правила',
    items: [
      {
        role: 'mod',
        cmd: '/time set day | night',
        copy: '/time set day',
        desc: 'Переключает время суток на день или ночь.',
      },
      {
        role: 'mod',
        cmd: '/weather clear | rain | thunder',
        copy: '/weather clear',
        desc: 'Очищает погоду или включает дождь/грозу.',
      },
      {
        role: 'admin',
        cmd: '/setworldspawn <X> <Y> <Z>',
        copy: '/setworldspawn ',
        desc: 'Устанавливает общую точку спавна мира (для новых игроков и при смерти без кровати).',
      },
      {
        role: 'mod',
        cmd: '/spawnpoint <ник> <X> <Y> <Z>',
        copy: '/spawnpoint ',
        desc: 'Устанавливает личную точку возрождения конкретному игроку.',
      },
      {
        role: 'admin',
        cmd: '/difficulty peaceful|easy|normal|hard',
        copy: '/difficulty normal',
        desc: 'Меняет сложность игры на сервере.',
      },
      {
        role: 'admin',
        cmd: '/gamerule keepInventory true | false',
        copy: '/gamerule keepInventory true',
        desc: 'Включает или выключает сохранение инвентаря после смерти глобально для всего мира.',
        note: 'Персональное сохранение вещей для отдельных игроков удобно включать во вкладке «Игроки».',
      },
      {
        role: 'admin',
        cmd: '/gamerule doDaylightCycle true | false',
        copy: '/gamerule doDaylightCycle false',
        desc: 'Включает или замораживает смену дня и ночи.',
      },
    ],
  },
  {
    group: 'Права, выдача предметов и эффекты (Админ)',
    items: [
      {
        role: 'admin',
        cmd: '/op <ник>',
        copy: '/op ',
        desc: 'Выдаёт игроку полные права администратора (OP) на сервере.',
        note: 'Для игрока с телефона указывай ник с точкой (например: /op .LaudableGoat202) или выдай роль во вкладке «Игроки».',
      },
      {
        role: 'admin',
        cmd: '/deop <ник>',
        copy: '/deop ',
        desc: 'Забирает права администратора (OP) у игрока.',
      },
      {
        role: 'admin',
        cmd: '/give <ник> <предмет> [кол-во]',
        copy: '/give ',
        desc: 'Выдаёт предмет в инвентарь игрока (например: /give bootcamp minecraft:elytra 1).',
      },
      {
        role: 'admin',
        cmd: '/effect give <ник> <эффект> <секунды>',
        copy: '/effect give ',
        desc: 'Накладывает эффект на игрока (например: night_vision, speed, regeneration).',
      },
      {
        role: 'admin',
        cmd: '/clear <ник>',
        copy: '/clear ',
        desc: 'Полностью очищает инвентарь указанного игрока.',
      },
    ],
  },
  {
    group: 'Производительность, карта, Chunky и кроссплей (Админ)',
    items: [
      {
        role: 'admin',
        cmd: '/tps',
        copy: '/tps',
        desc: 'Показывает тики в секунду за 1, 5 и 15 минут (норма — 20.0 TPS).',
      },
      {
        role: 'admin',
        cmd: '/mspt',
        copy: '/mspt',
        desc: 'Показывает время обработки одного тика в миллисекундах (норма — ниже 50 мс).',
      },
      {
        role: 'admin',
        cmd: '/save-all',
        copy: '/save-all',
        desc: 'Принудительно сохраняет все чанки мира и данные игроков на диск.',
      },
      {
        role: 'admin',
        cmd: '/worldborder center <X> <Z>  и  /worldborder set <размер>',
        copy: '/worldborder set 8000',
        desc: 'Задаёт центр и размер границы мира, чтобы игроки не раздули диск NVMe на десятки гигабайт.',
      },
      {
        role: 'admin',
        cmd: '/chunky center <X> <Z>  →  /chunky radius 4000  →  /chunky start',
        copy: '/chunky progress',
        desc: 'Предгенерация чанков вокруг спавна (убирает лаги при исследовании мира).',
        note: 'Перед запуском /chunky start включи «Режим обслуживания (2 ч)» во вкладке «Обзор», чтобы авто-сон не выключил EC2.',
      },
      {
        role: 'admin',
        cmd: '/chunky pause | cancel',
        copy: '/chunky pause',
        desc: 'Ставит на паузу или отменяет текущую предгенерацию чанков Chunky.',
      },
      {
        role: 'admin',
        cmd: '/geyser version',
        copy: '/geyser version',
        desc: 'Показывает версию Geyser и поддерживаемые версии Minecraft Bedrock на телефонах.',
      },
    ],
  },
];

function renderCommands() {
  const container = el('commandsContainer');
  if (!container) return;
  const q = (el('commandSearch')?.value || '').trim().toLowerCase();
  const role = state.cmdRole;

  let totalShown = 0;
  const html = COMMANDS_CATALOG.map((group) => {
    const items = group.items.filter((item) => {
      if (role !== 'all' && item.role !== role) return false;
      if (!q) return true;
      const hay = `${item.cmd} ${item.desc} ${item.note || ''} ${group.group}`.toLowerCase();
      return hay.includes(q);
    });
    totalShown += items.length;
    if (!items.length) return '';
    return `
      <section class="cmd-group">
        <h3 class="cmd-group-title">${escapeHtml(group.group)}</h3>
        <ul class="cmd-list">
          ${items.map((item) => {
            const roleLabel = item.role === 'admin' ? 'Админ' : 'Модератор';
            const roleTone = item.role === 'admin' ? 'warn' : 'bedrock';
            return `
              <li class="cmd-item">
                <div class="cmd-main">
                  <div class="cmd-head">
                    <span class="status-badge" data-tone="${roleTone}" data-plain="true">${roleLabel}</span>
                    <code class="cmd-syntax">${escapeHtml(item.cmd)}</code>
                  </div>
                  <p class="cmd-desc">${escapeHtml(item.desc)}</p>
                  ${item.note ? `<p class="cmd-note">${escapeHtml(item.note)}</p>` : ''}
                </div>
                <button type="button" class="btn btn-sm" data-copy-cmd="${escapeHtml(item.copy)}">Копировать</button>
              </li>
            `;
          }).join('')}
        </ul>
      </section>
    `;
  }).join('');

  container.innerHTML = html;
  el('commandsEmpty').hidden = totalShown > 0;
}

function renderGuestStatus(data) {
  state.guestStatus = data;
  const phase = data?.bootPhase || 'unknown';
  const host = data?.publicHost || 'server.duckdns.org';
  const javaPort = data?.javaPort || 25565;
  const bedrockPort = data?.bedrockPort || 19132;

  const badge = el('guestStatusBadge');
  const statusMap = {
    sleeping: { text: 'Спит · $0/ч', tone: 'muted' },
    ec2_starting: { text: 'Запуск EC2…', tone: 'warn' },
    ec2_booting: { text: 'Сеть и DNS…', tone: 'warn' },
    paper_starting: { text: 'Загрузка мира…', tone: 'warn' },
    paper_stopped: { text: 'Paper остановлен', tone: 'warn' },
    stopping: { text: 'Выключение…', tone: 'warn' },
    online: { text: `Онлайн · ${data.online ?? 0}/${data.maxPlayers || 20}`, tone: 'ok' },
    unknown: { text: 'Недоступен', tone: 'danger' },
  };
  const info = statusMap[phase] || statusMap.unknown;
  badge.textContent = info.text;
  badge.dataset.tone = info.tone;

  const summaryMap = {
    sleeping: 'Сервер сейчас спит для экономии ресурсов. Нажми «Разбудить сервер» — через ~60 секунд можно заходить с ПК и телефона.',
    ec2_starting: 'Сервер просыпается (шаг 1/3: запуск AWS EC2). Страница обновится автоматически.',
    ec2_booting: 'Виртуальная машина запущена (шаг 2/3: обновление DNS и запуск агента).',
    paper_starting: 'Почти готово (шаг 3/3: загрузка мира Paper и плагинов Geyser/Floodgate).',
    paper_stopped: 'Машина включена, но сам Minecraft-сервер остановлен администратором.',
    stopping: 'Сервер сохраняет мир и засыпает…',
    online: 'Сервер онлайн и готов к игре! Подключайся по адресам ниже.',
    unknown: 'Не удалось получить статус сервера. Попробуйте обновить чуть позже.',
  };
  el('guestSummary').textContent = summaryMap[phase] || summaryMap.unknown;

  el('guestWakeBtn').hidden = phase !== 'sleeping';

  const showRail = ['ec2_starting', 'ec2_booting', 'paper_starting'].includes(phase);
  el('guestBootRail').hidden = !showRail;
  if (showRail) {
    el('guestBootStep1').dataset.state = phase === 'ec2_starting' ? 'active' : 'done';
    el('guestBootStep2').dataset.state = phase === 'ec2_booting' ? 'active' : phase === 'paper_starting' ? 'done' : 'pending';
    el('guestBootStep3').dataset.state = phase === 'paper_starting' ? 'active' : 'pending';
  }

  el('guestJavaAddr').textContent = `${host}:${javaPort}`;
  el('guestBedrockAddr').textContent = `${host} · порт ${bedrockPort}`;
}

async function refreshGuestStatus(silent = false) {
  try {
    const resp = await fetch('/api/public/status', { credentials: 'same-origin' });
    const data = await resp.json();
    if (!resp.ok) throw new Error(data.error || `HTTP ${resp.status}`);
    renderGuestStatus(data);
  } catch (err) {
    if (!silent) notify(err.message || 'Не удалось обновить статус');
  }
}

async function copyText(text, label) {
  try {
    await navigator.clipboard.writeText(text);
    notify(`${label} скопирован: ${text}`);
  } catch {
    notify(`Скопируйте вручную: ${text}`);
  }
}

function bindEvents() {
  // Password show/hide toggle
  el('togglePassword').addEventListener('click', () => {
    const input = el('panelPassword');
    const visible = input.type === 'text';
    input.type = visible ? 'password' : 'text';
    el('togglePassword').setAttribute('aria-pressed', String(!visible));
    el('togglePassword').textContent = visible ? 'Показать' : 'Скрыть';
  });

  // Login form
  el('loginForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const btn = el('loginSubmit');
    const errEl = el('loginError');
    errEl.textContent = '';
    btn.disabled = true;
    try {
      await api('/login', { body: { password: el('panelPassword').value } });
      el('panelPassword').value = '';
      showAppShell();
      await refreshOverview();
    } catch (err) {
      errEl.textContent = err.message;
    } finally {
      btn.disabled = false;
    }
  });

  // Logout
  el('logoutBtn').addEventListener('click', async () => {
    try {
      await api('/logout', { method: 'POST', body: {} });
    } catch {
      // Ignore logout errors.
    }
    showAuthGate('');
  });

  // Tab navigation + keyboard arrow support
  const tabs = Array.from(document.querySelectorAll('[role="tab"]'));
  tabs.forEach((tab, idx) => {
    tab.addEventListener('click', () => selectTab(tab.dataset.tab));
    tab.addEventListener('keydown', (e) => {
      let nextIdx = idx;
      if (e.key === 'ArrowRight') nextIdx = (idx + 1) % tabs.length;
      else if (e.key === 'ArrowLeft') nextIdx = (idx - 1 + tabs.length) % tabs.length;
      else if (e.key === 'Home') nextIdx = 0;
      else if (e.key === 'End') nextIdx = tabs.length - 1;
      else return;
      e.preventDefault();
      tabs[nextIdx].focus();
      selectTab(tabs[nextIdx].dataset.tab);
    });
  });

  // Copy buttons
  el('copyJavaBtn').addEventListener('click', () => copyText(el('javaAddressValue').textContent, 'Java-адрес'));
  el('copyBedrockHostBtn').addEventListener('click', () => copyText(el('bedrockHostValue').textContent, 'Bedrock-адрес'));
  el('copyBedrockPortBtn').addEventListener('click', () => copyText(el('bedrockPortValue').textContent, 'Bedrock-порт'));

  // Power & lifecycle actions
  el('refreshOverviewBtn').addEventListener('click', () => refreshOverview());

  el('wakeServerBtn').addEventListener('click', async () => {
    const btn = el('wakeServerBtn');
    btn.disabled = true;
    try {
      await api('/server/wake', { method: 'POST', body: {} });
      notify('Команда пробуждения отправлена в AWS. Запуск займёт около 60 секунд.');
      await refreshOverview(true);
    } catch (err) {
      notify(err.message);
    } finally {
      btn.disabled = false;
    }
  });

  el('startPaperBtn').addEventListener('click', async () => {
    const btn = el('startPaperBtn');
    btn.disabled = true;
    try {
      await api('/server/start-mc', { method: 'POST', body: {} });
      notify('Запуск Paper запрошен.');
      await refreshOverview(true);
    } catch (err) {
      notify(err.message);
    } finally {
      btn.disabled = false;
    }
  });

  el('toggleMaintenanceBtn').addEventListener('click', async () => {
    const current = Boolean(state.overview?.agent?.maintenanceActive);
    try {
      await api('/server/maintenance', { method: 'POST', body: { enabled: !current, durationMinutes: 120 } });
      notify(!current ? 'Режим обслуживания включён на 2 часа (авто-усыпление на паузе).' : 'Режим обслуживания выключен.');
      await refreshOverview(true);
    } catch (err) {
      notify(err.message);
    }
  });

  el('sleepNowBtn').addEventListener('click', async () => {
    const ok = await confirmAction({
      title: 'Усыпить сервер сейчас?',
      text: 'Paper сохранит мир, отключит игроков и выключит AWS EC2 ($0.00/ч). Разбудить его снова можно в любой момент.',
      acceptLabel: 'Усыпить EC2',
      danger: true,
    });
    if (!ok) return;
    try {
      await api('/server/sleep', { method: 'POST', body: {} });
      notify('Начато штатное сохранение мира и усыпление EC2.');
      await refreshOverview(true);
    } catch (err) {
      notify(err.message);
    }
  });

  // Stop schedule modal
  el('openStopDialogBtn').addEventListener('click', () => el('stopScheduleDialog').showModal());
  el('closeStopDialogBtn').addEventListener('click', () => el('stopScheduleDialog').close());
  el('cancelStopDialogBtn').addEventListener('click', () => el('stopScheduleDialog').close());

  el('stopScheduleForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const delaySeconds = Number(el('stopDelaySelect').value);
    const sleepEc2 = el('stopSleepEc2Checkbox').checked;
    try {
      await api('/stop/schedule', { body: { delaySeconds, sleepEc2 } });
      el('stopScheduleDialog').close();
      notify(sleepEc2 ? 'Таймер усыпления запущен.' : 'Таймер остановки Paper запущен.');
      await refreshOverview(true);
    } catch (err) {
      notify(err.message);
    }
  });

  el('cancelStopBtn').addEventListener('click', async () => {
    try {
      await api('/stop/cancel', { method: 'POST', body: {} });
      state.stopCountdownAt = 0;
      updateScheduledStopBanner();
      notify('Таймер остановки отменён.');
      await refreshOverview(true);
    } catch (err) {
      notify(err.message);
    }
  });

  // Players tab: whitelist toggle switch
  el('whitelistToggleInput').addEventListener('change', async (e) => {
    const input = e.target;
    const next = input.checked;
    if (next) {
      const willKick = state.players.filter(
        (p) => p.online && p.whitelisted === false && p.role !== 'Администратор'
      );
      if (willKick.length > 0) {
        const names = willKick.map((p) => p.name).join(', ');
        const ok = await confirmAction({
          title: 'Включить вход по белому списку?',
          text: `Сейчас в сети игроки не из списка (${names}). При включении они будут отключены с сервера.`,
          acceptLabel: 'Включить и кикнуть',
          danger: true,
        });
        if (!ok) {
          input.checked = false;
          return;
        }
      }
    }
    input.disabled = true;
    try {
      const res = await api('/whitelist/toggle', { body: { enabled: next } });
      state.whitelistEnabled = Boolean(res.enabled);
      renderWhitelistControl();
      if (res.pendingRestart) {
        notify(`Вход по списку ${res.enabled ? 'включён' : 'выключен'} в server.properties (применится при запуске Paper).`);
      } else if (res.enabled && res.kicked > 0) {
        notify(`Вход по списку включён. Отключено игроков не из списка: ${res.kicked}.`);
      } else {
        notify(res.enabled ? 'Вход по белому списку включён.' : 'Вход по белому списку выключен (свободный вход).');
      }
      await refreshOverview(true);
    } catch (err) {
      input.checked = !next;
      if (err.status === 404) {
        notify('Обновите BlockPanel 2.1.0 и panel_agent.py на сервере AWS EC2.');
      } else {
        notify(err.message);
      }
    } finally {
      renderWhitelistControl();
    }
  });

  // Players tab
  document.querySelectorAll('[data-filter]').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.playerFilter = btn.dataset.filter;
      document.querySelectorAll('[data-filter]').forEach((b) => {
        b.setAttribute('aria-pressed', String(b === btn));
      });
      renderPlayers();
    });
  });

  el('playerSearch').addEventListener('input', renderPlayers);

  document.addEventListener('keydown', (e) => {
    if (!state.authenticated) return;
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
      e.preventDefault();
      selectTab('players');
      el('playerSearch').focus();
    }
  });

  el('playersBody').addEventListener('click', async (e) => {
    const btn = e.target.closest('[data-wl-action]');
    if (!btn) return;
    const adding = btn.dataset.wlAction === 'add';
    const name = btn.dataset.name;
    const uuid = btn.dataset.id;
    const player = state.players.find((p) => p.id === uuid || p.name === name);

    if (!adding && state.whitelistEnabled === true && player?.online && player.role !== 'Администратор') {
      const ok = await confirmAction({
        title: 'Убрать игрока из белого списка?',
        text: `${name} сейчас играет на сервере. При удалении из белого списка он будет отключён.`,
        acceptLabel: 'Убрать и кикнуть',
        danger: true,
      });
      if (!ok) return;
    }

    btn.disabled = true;
    try {
      const res = await api('/whitelist/player', {
        body: { name, uuid, whitelisted: adding },
      });
      if (res.async) {
        notify(adding
          ? `Запрос Floodgate отправлен: ${name} добавляется в белый список (поиск Xbox XUID)…`
          : `Запрос Floodgate отправлен: ${name} удаляется из белого списка…`);
        setTimeout(() => loadPlayers(true), 2500);
      } else if (adding) {
        notify(`${name} добавлен в белый список.`);
      } else if (res.kicked) {
        notify(`${name} убран из белого списка и отключён с сервера.`);
      } else {
        notify(`${name} убран из белого списка.`);
      }
      await loadPlayers();
    } catch (err) {
      if (err.status === 404) {
        notify('Обновите BlockPanel 2.1.0 и panel_agent.py на сервере AWS EC2.');
      } else {
        notify(err.message);
      }
      btn.disabled = false;
    }
  });

  el('playersBody').addEventListener('change', async (e) => {
    const target = e.target;
    const kind = target.dataset.kind;
    if (!kind) return;
    const name = target.dataset.name;
    const uuid = target.dataset.id;

    try {
      if (kind === 'mode') {
        await api('/mode', { body: { name, uuid, mode: target.value } });
        notify(`Режим для ${name}: ${target.value}`);
      } else if (kind === 'keepInventory') {
        await api('/keep-inventory', { body: { name, uuid, enabled: target.checked } });
        notify(`Сохранение вещей для ${name}: ${target.checked ? 'вкл' : 'выкл'}`);
      } else if (kind === 'role') {
        if (target.value === 'Администратор') {
          const ok = await confirmAction({
            title: 'Выдать права администратора?',
            text: `Игрок ${name} получит полный доступ (OP) на сервере Minecraft.`,
            acceptLabel: 'Выдать права',
            danger: true,
          });
          if (!ok) {
            await loadPlayers();
            return;
          }
        }
        await api('/role', { body: { name, uuid, role: target.value } });
        notify(`Роль для ${name}: ${target.value}`);
      }
      await loadPlayers();
    } catch (err) {
      notify(err.message);
      await loadPlayers();
    }
  });

  // Add player modal
  el('openAddPlayerBtn').addEventListener('click', () => {
    el('addPlayerForm').reset();
    el('newPlayerWhitelist').checked = true;
    el('addPlayerDialog').showModal();
  });
  el('closeAddPlayerBtn').addEventListener('click', () => el('addPlayerDialog').close());
  el('cancelAddPlayerBtn').addEventListener('click', () => el('addPlayerDialog').close());

  el('addPlayerForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const name = el('newPlayerName').value.trim();
    const role = el('newPlayerRole').value;
    const whitelist = el('newPlayerWhitelist').checked;
    try {
      const res = await api('/add', { body: { name, role, whitelist } });
      el('addPlayerDialog').close();
      if (whitelist && res.async) {
        notify(`Игрок ${name} добавлен; Floodgate добавляет его в белый список по Xbox XUID…`);
        setTimeout(() => loadPlayers(true), 2500);
      } else if (whitelist && res.whitelisted) {
        notify(`Игрок ${name} добавлен и внесён в белый список.`);
      } else {
        notify(`Игрок ${name} добавлен.`);
      }
      await loadPlayers();
    } catch (err) {
      notify(err.message);
    }
  });

  // Chunks form
  el('chunksForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const viewDistance = Number(el('viewDistanceInput').value);
    const simulationDistance = Number(el('simulationDistanceInput').value);
    try {
      const res = await api('/settings/chunks', { body: { viewDistance, simulationDistance } });
      notify(res.pendingRestart ? 'Сохранено. Применится после перезапуска Paper.' : 'Прогрузка чанков обновлена.');
    } catch (err) {
      notify(err.message);
    }
  });

  // Plugin upload & drag-drop
  const dropzone = el('pluginUploadForm');
  ['dragenter', 'dragover'].forEach((evt) => {
    dropzone.addEventListener(evt, (e) => {
      e.preventDefault();
      dropzone.dataset.drag = 'true';
    });
  });
  ['dragleave', 'drop'].forEach((evt) => {
    dropzone.addEventListener(evt, () => {
      dropzone.dataset.drag = 'false';
    });
  });
  dropzone.addEventListener('drop', (e) => {
    e.preventDefault();
    if (e.dataTransfer?.files?.length) {
      el('pluginFileInput').files = e.dataTransfer.files;
    }
  });

  el('pluginUploadForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const input = el('pluginFileInput');
    const file = input.files?.[0];
    if (!file) return;
    if (!file.name.toLowerCase().endsWith('.jar')) {
      notify('Можно загружать только файлы с расширением .jar');
      return;
    }
    if (file.size > 100 * 1024 * 1024) {
      notify('Размер файла превышает 100 МБ');
      return;
    }
    const formData = new FormData();
    formData.append('file', file);
    el('uploadPluginBtn').disabled = true;
    try {
      await api('/plugins/upload', { method: 'POST', body: formData });
      input.value = '';
      notify(`Плагин ${file.name} загружен в очередь ожидания.`);
      await loadPlugins();
    } catch (err) {
      notify(err.message);
    } finally {
      el('uploadPluginBtn').disabled = false;
    }
  });

  el('pendingPluginsList').addEventListener('click', async (e) => {
    const btn = e.target.closest('[data-delete-plugin]');
    if (!btn) return;
    const name = btn.dataset.deletePlugin;
    try {
      await api(`/plugins/${encodeURIComponent(name)}`, { method: 'DELETE' });
      notify(`Файл ${name} удалён из очереди.`);
      await loadPlugins();
    } catch (err) {
      notify(err.message);
    }
  });

  el('applyPluginsBtn').addEventListener('click', async () => {
    const restart = state.overview?.bootPhase === 'online';
    const ok = await confirmAction({
      title: restart ? 'Применить плагины с перезапуском?' : 'Перенести плагины в папку plugins?',
      text: restart
        ? 'Paper штатно остановится, плагины из очереди переместятся в plugins/, и сервер снова запустится.'
        : 'Все .jar файлы из очереди переместятся в папку plugins/ и загрузятся при следующем старте.',
      acceptLabel: 'Применить',
      danger: false,
    });
    if (!ok) return;
    try {
      const res = await api('/plugins/apply', { body: { restart } });
      notify(`Установлено плагинов: ${res.applied?.length || 0}.`);
      await loadPlugins();
      await refreshOverview(true);
    } catch (err) {
      notify(err.message);
    }
  });

  // Guest wake & copy buttons
  el('guestRefreshBtn').addEventListener('click', () => refreshGuestStatus(false));
  el('guestWakeBtn').addEventListener('click', async () => {
    const btn = el('guestWakeBtn');
    btn.disabled = true;
    try {
      const resp = await fetch('/api/public/wake', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body: '{}',
      });
      const data = await resp.json().catch(() => ({}));
      if (!resp.ok || data.error) {
        throw new Error(data.error || `Ошибка HTTP ${resp.status}`);
      }
      notify('Команда пробуждения отправлена! Сервер запустится примерно за 60 секунд.');
      await refreshGuestStatus(true);
    } catch (err) {
      notify(err.message || 'Не удалось разбудить сервер');
    } finally {
      btn.disabled = false;
    }
  });
  el('guestCopyJavaBtn').addEventListener('click', () => {
    const host = state.guestStatus?.publicHost || 'server.duckdns.org';
    const port = state.guestStatus?.javaPort || 25565;
    copyText(`${host}:${port}`, 'Java-адрес');
  });
  el('guestCopyBedrockBtn').addEventListener('click', () => {
    const host = state.guestStatus?.publicHost || 'server.duckdns.org';
    copyText(host, 'Bedrock-адрес');
  });

  // Commands reference filters, search, and copy
  document.querySelectorAll('[data-cmd-role]').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.cmdRole = btn.dataset.cmdRole;
      document.querySelectorAll('[data-cmd-role]').forEach((b) => {
        b.setAttribute('aria-pressed', String(b === btn));
      });
      renderCommands();
    });
  });
  el('commandSearch').addEventListener('input', renderCommands);
  el('commandsContainer').addEventListener('click', (e) => {
    const btn = e.target.closest('[data-copy-cmd]');
    if (!btn) return;
    copyText(btn.dataset.copyCmd, 'Команда');
  });

  // Logs
  document.querySelectorAll('[data-log-level]').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.logLevel = btn.dataset.logLevel;
      document.querySelectorAll('[data-log-level]').forEach((b) => {
        b.setAttribute('aria-pressed', String(b === btn));
      });
      loadLogs();
    });
  });
  el('refreshLogsBtn').addEventListener('click', loadLogs);

  setInterval(updateScheduledStopBanner, 1000);
}

async function init() {
  bindEvents();
  try {
    await api('/session');
    showAppShell();
    await refreshOverview();
  } catch {
    showAuthGate('');
  }
}

init();
