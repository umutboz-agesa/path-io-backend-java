#!/usr/bin/env bash
#
# YALNIZ Java servislerini durdurur.
#
#   ./scripts/java-stop.sh                  # local ortam portları
#   ./scripts/java-stop.sh --env dev
#   ./scripts/java-stop.sh --only worker
#   ./scripts/java-stop.sh --force          # SIGTERM beklemeden SIGKILL
#
# Docker'a, Node'a ve portala DOKUNMAZ — Node'un stop.sh'ı altyapıyı da durdurur,
# bu script kasıtlı olarak durdurmaz.
#
# Önce SIGTERM: Spring kapanış kancaları çalışsın diye. Worker'ın @PreDestroy'u
# tüketici döngüsünü düzgün durduruyor; SIGKILL ile ölürse pending mesajlar
# tüketicide asılı kalır ve sonraki açılışta devralınmayı bekler.

set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

ENV_NAME="local"; ONLY=""; FORCE=0
while [ $# -gt 0 ]; do
  case "$1" in
    --env)   ENV_NAME="${2:?}"; shift 2 ;;
    --only)  ONLY="${2:?}";     shift 2 ;;
    --force) FORCE=1; shift ;;
    -h|--help) sed -n '2,14p' "$0"; exit 0 ;;
    *) echo "Bilinmeyen argüman: $1" >&2; exit 2 ;;
  esac
done

ENV_FILE="$ROOT/scripts/env/${ENV_NAME}.env"
[ -f "$ENV_FILE" ] && { set -a; . "$ENV_FILE"; set +a; }
LOG_DIR="${APPINSIGHT_LOG_DIR:-$ROOT/.run/$ENV_NAME}"

wanted() { [ -z "$ONLY" ] && return 0; case ",$ONLY," in *",$1,"*) return 0 ;; *) return 1 ;; esac; }

echo "🛑 Java servisleri durduruluyor  (ortam: $ENV_NAME)"
targets=""
for entry in "admin:${ADMIN_PORT:-8080}" "realtime:${REALTIME_PORT:-3011}" \
             "worker:${WORKER_PORT:-8090}" "gcl:${GCL_PORT:-8095}"; do
  name="${entry%%:*}"; port="${entry##*:}"
  wanted "$name" || continue
  for pid in $(lsof -nP -iTCP:"$port" -sTCP:LISTEN -t 2>/dev/null); do
    case "$(ps -p "$pid" -o comm= 2>/dev/null)" in
      *java*)
        if [ "$FORCE" = "1" ]; then
          kill -9 "$pid" 2>/dev/null && echo "  ✓ $name (:$port) zorla kapatıldı"
        else
          kill "$pid" 2>/dev/null && echo "  … $name (:$port) kapanıyor (pid $pid)"
          targets="$targets $pid:$name:$port"
        fi
        ;;
      *) echo "  ⏭  :$port Java değil ($(ps -p "$pid" -o comm= 2>/dev/null)) — atlandı" ;;
    esac
  done
done

# Portal — yalnız bu ortam onu başlatıyorsa durdurulur (simetri).
# Vite bir node süreci; java döngüsüne girmediği için ayrı ele alınıyor.
if [ "${START_PORTAL:-false}" = "true" ] || [ "${START_PORTAL:-false}" = "1" ]; then
  if wanted portal; then
    for pid in $(lsof -nP -iTCP:"${PORTAL_PORT:-5173}" -sTCP:LISTEN -t 2>/dev/null); do
      case "$(ps -p "$pid" -o comm= 2>/dev/null)" in
        *node*) kill "$pid" 2>/dev/null && echo "  ✓ portal (:${PORTAL_PORT:-5173}) kapatıldı" ;;
        *)      echo "  ⏭  :${PORTAL_PORT:-5173} node değil — atlandı" ;;
      esac
    done
  fi
fi

# SIGTERM verilenleri bekle, inatçıysa SIGKILL
if [ -n "$targets" ]; then
  for i in $(seq 1 15); do
    alive=0
    for t in $targets; do kill -0 "${t%%:*}" 2>/dev/null && alive=1; done
    [ "$alive" = "0" ] && break
    sleep 1
  done
  for t in $targets; do
    pid="${t%%:*}"; rest="${t#*:}"; name="${rest%%:*}"; port="${rest##*:}"
    if kill -0 "$pid" 2>/dev/null; then
      kill -9 "$pid" 2>/dev/null && echo "  ⚠ $name yanıt vermedi, zorla kapatıldı"
    else
      echo "  ✓ $name (:$port) kapandı"
    fi
  done
fi

rm -f "$LOG_DIR"/*.pid 2>/dev/null
[ -z "$targets" ] && [ "$FORCE" = "0" ] && echo "  (çalışan Java servisi bulunamadı)"
echo "  Docker ve Node'a dokunulmadı."
