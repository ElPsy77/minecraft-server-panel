#!/usr/bin/env bash
set -euo pipefail

STATE_URL="${AUTOSTOP_STATE_URL:-http://127.0.0.1:8765/api/autostop-state}"
COUNTER_DIR="/run/blockpanel"
COUNTER_FILE="${COUNTER_DIR}/idle-count"
MIN_UPTIME_SECONDS=600
WEB_GRACE_SECONDS=600
IDLE_LIMIT=4 # 4 checks * 5 min = 20 minutes idle

mkdir -p "${COUNTER_DIR}"

reset_counter() {
  echo "0" > "${COUNTER_FILE}"
  exit 0
}

# Avoid grep -q under pipefail (early close triggers SIGPIPE 141)
SSH_WHO="$(who || true)"
SSH_SOCKETS="$(ss -H -tn state established '( sport = :22 )' 2>/dev/null || true)"
if [[ -n "${SSH_WHO}" || -n "${SSH_SOCKETS}" ]]; then
  reset_counter
fi

STATE_JSON="$(curl -fsS -m 4 "${STATE_URL}" || true)"
if [[ -z "${STATE_JSON}" ]]; then
  echo "panel-agent unreachable; skipping idle increment" >&2
  exit 0
fi

# Fallback TCP player check if Paper is running but BlockPanel API timed out (e.g. GC pause or unset token)
MC_SOCKETS="$(ss -H -tn state established '( sport = :25565 )' 2>/dev/null || true)"
MC_TCP_BUSY="no"
if [[ -n "${MC_SOCKETS}" ]]; then
  MC_TCP_BUSY="yes"
fi

SHOULD_RESET="$(python3 - <<'PY' "${STATE_JSON}" "${MIN_UPTIME_SECONDS}" "${WEB_GRACE_SECONDS}" "${MC_TCP_BUSY}"
import json, sys
data = json.loads(sys.argv[1])
min_uptime = int(sys.argv[2])
web_grace = int(sys.argv[3])
mc_tcp_busy = sys.argv[4] == "yes"
mc_active = bool(data.get("minecraftActive", False))
plugin_ready = bool(data.get("pluginReady", False))
busy = (
    int(data.get("uptimeSeconds", 0)) < min_uptime
    or bool(data.get("maintenanceActive", False))
    or bool(data.get("scheduledStopActive", False))
    or int(data.get("onlinePlayers", 0)) > 0
    or int(data.get("secondsSinceWebActivity", 999999)) < web_grace
    or (mc_active and not plugin_ready and mc_tcp_busy)
)
print("yes" if busy else "no")
PY
)"

if [[ "${SHOULD_RESET}" == "yes" ]]; then
  reset_counter
fi

COUNT=0
if [[ -f "${COUNTER_FILE}" ]]; then
  COUNT="$(cat "${COUNTER_FILE}" 2>/dev/null || echo 0)"
fi
[[ "${COUNT}" =~ ^[0-9]+$ ]] || COUNT=0
COUNT=$((COUNT + 1))
echo "${COUNT}" > "${COUNTER_FILE}"

echo "BlockPanel autostop idle streak: ${COUNT}/${IDLE_LIMIT}"
if [[ "${COUNT}" -ge "${IDLE_LIMIT}" ]]; then
  echo "Idle threshold reached (20 min). Stopping Minecraft cleanly and powering off EC2."
  /usr/bin/systemctl stop minecraft.service || true
  for _ in $(seq 1 90); do
    if ! /usr/bin/systemctl is-active --quiet minecraft.service; then
      /sbin/poweroff
      exit 0
    fi
    sleep 1
  done
  echo "minecraft.service did not stop cleanly; skipping poweroff to protect world." >&2
  exit 1
fi
