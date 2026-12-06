#!/usr/bin/env bash
# Writes .env for the source Compose stack when phones on the same Wi-Fi use it and a local
# model server answers. Secrets already in .env are kept; run it again to switch servers.
#
#   bash infra/compose/lan-env.sh pc [<IP> [<key>]]       # llama-server here or on <IP>, port 8080
#   bash infra/compose/lan-env.sh phone <phone IP> <key>  # BigMoeOnEdge on a phone, port 8765
#
# MODEL_NAME (default qwen3.6-uncensored) is the name the apps show; keep "qwen3.6" in it so the
# Qwen thinking switch applies. PC_IP overrides this computer's detected LAN address; under WSL,
# pass the Windows address, as WSL's own is not reachable from the phone. RAKAZO_WEB_PORT and
# RAKAZO_API_PORT move the stack off ports 5173 and 3100 when other programs use them.
set -euo pipefail
cd "$(dirname "$0")/../.."

usage() {
  sed -n '5,6p' "$0" | sed 's/^#  */usage: /' >&2
  exit 1
}

mode=${1:-}
case "$mode" in
  pc) [ $# -le 3 ] || usage ;;
  phone) [ $# -eq 3 ] || usage ;;
  *) usage ;;
esac

detect_ip() {
  if command -v ip >/dev/null 2>&1; then
    ip -4 route get 1.1.1.1 2>/dev/null | awk '{ for (i = 1; i < NF; i++) if ($i == "src") { print $(i + 1); exit } }'
  elif command -v ipconfig >/dev/null 2>&1; then
    ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || true
  fi
}

pc_ip=${PC_IP:-$(detect_ip)}
[ -n "$pc_ip" ] || { echo "Could not find this computer's LAN address; run again with PC_IP=..." >&2; exit 1; }
model=${MODEL_NAME:-qwen3.6-uncensored}

[ -f .env ] || cp .env.example .env

get() { grep -E "^$1=" .env | tail -n 1 | cut -d= -f2- || true; }

put() {
  local tmp
  tmp=$(mktemp)
  awk -v key="$1" -v value="$2" '
    index($0, key "=") == 1 { if (!done) print key "=" value; done = 1; next }
    { print }
    END { if (!done) print key "=" value }
  ' .env >"$tmp"
  cat "$tmp" >.env
  rm -f "$tmp"
}

secret() {
  case "$(get "$1")" in
    "" | replace-with-*) put "$1" "$(openssl rand -hex "$2")" ;;
  esac
}

secret POSTGRES_PASSWORD 16
secret POSTGRES_APP_PASSWORD 16
secret BETTER_AUTH_SECRET 32
secret ENCRYPTION_KEY 32
secret SCREEN_PROXY_SECRET 32
secret SANDBOX_SUPERVISOR_TOKEN 32
for url in DATABASE_URL:POSTGRES_APP_PASSWORD DATABASE_MIGRATION_URL:POSTGRES_PASSWORD; do
  value=$(get "${url%%:*}")
  case "$value" in
    *REPLACE_WITH_*) put "${url%%:*}" "${value/REPLACE_WITH_${url#*:}/$(get "${url#*:}")}" ;;
  esac
done

for port in RAKAZO_WEB_PORT RAKAZO_API_PORT; do
  if [ -n "${!port:-}" ]; then put "$port" "${!port}"; fi
done
web=http://$pc_ip:$(get RAKAZO_WEB_PORT | grep . || echo 5173)
put RAKAZO_WEB_BIND 0.0.0.0
put WEB_ORIGIN "$web"
put BETTER_AUTH_URL "$web"
put API_URL "$web"

if [ "$mode" = pc ]; then
  put RAKAZO_LOCAL_MODELS_URL "http://${2:-$pc_ip}:8080/v1"
  # The key llama-server was started with (--api-key), if any.
  put RAKAZO_LOCAL_MODELS_API_KEY "${3:-}"
  put RAKAZO_LOCAL_CONTEXT_WINDOW 131072
  put MODEL_STREAM_IDLE_TIMEOUT_MS ""
else
  put RAKAZO_LOCAL_MODELS_URL "http://$2:8765/v1"
  put RAKAZO_LOCAL_MODELS_API_KEY "$3"
  put RAKAZO_LOCAL_CONTEXT_WINDOW 32768
  # A phone can take minutes to read a bot's first prompt.
  put MODEL_STREAM_IDLE_TIMEOUT_MS 900000
fi
put RAKAZO_LOCAL_MODELS "$model"
# Unset, a thinking model gets room for its reasoning as well as the answer.
put RAKAZO_LOCAL_MAX_TOKENS ""
put PI_DEFAULT_PROVIDER local
put PI_DEFAULT_MODEL "$model"
put PI_DEFAULT_CREDENTIALS host

echo "Wrote .env: open $web, model $model at $(get RAKAZO_LOCAL_MODELS_URL)."
echo "Back up ENCRYPTION_KEY from .env; encrypted content cannot be recovered without it."
