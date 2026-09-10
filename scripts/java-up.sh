#!/usr/bin/env bash
#
# Java servislerini başlatır. Node'a ve Docker'a DOKUNMAZ.
#
# Kullanım:
#   ./scripts/java-up.sh              # gölge mod (varsayılan, güvenli)
#   ./scripts/java-up.sh live         # canlı mod — Node worker'ı kapalı olmalı
#   ./scripts/java-up.sh shadow --with-gcl
#
# Gölge mod: ayrı consumer group + dry-run. Java okur, hesaplar, hiçbir şey yazmaz
# ve push göndermez. Node ile paralel çalışabilir.
#
# Canlı mod: Node'un consumer group'unu devralır ve yazar. Node worker'ı aynı anda
# çalışırsa VERİ ÇİFTLENİR — script bunu kontrol edip reddeder.

set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_DIR="${APPINSIGHT_LOG_DIR:-$ROOT/.run}"
mkdir -p "$LOG_DIR"

MODE="shadow"
WITH_GCL=0
for arg in "$@"; do
  case "$arg" in
    shadow|live) MODE="$arg" ;;
    --with-gcl)  WITH_GCL=1 ;;
    *) echo "Bilinmeyen argüman: $arg" >&2; exit 2 ;;
  esac
done

# ── Ön koşul: Postgres + Redis ───────────────────────────────────────────────
for c in insight_postgres insight_redis; do
  if [ "$(docker inspect -f '{{.State.Running}}' "$c" 2>/dev/null)" != "true" ]; then
    echo "✗ $c çalışmıyor. Önce:  docker compose -f backend/docker-compose.yml up -d" >&2
    exit 1
  fi
done

# ── Canlı mod güvenlik kilidi ────────────────────────────────────────────────
if [ "$MODE" = "live" ]; then
  if lsof -nP -iTCP:3000 -sTCP:LISTEN -t >/dev/null 2>&1; then
    echo "✗ CANLI MOD REDDEDİLDİ — Node (:3000) ayakta." >&2
    echo "  İkisi birden yazarsa ekran olayları ve funnel durumu çiftlenir." >&2
    echo "  Önce Node'u durdur:  bash stop.sh" >&2
    exit 1
  fi
  echo "⚠  CANLI MOD — Java Node'un consumer group'unu devralıyor ve YAZACAK."
fi

if [ "$MODE" = "live" ]; then
  WORKER_ARGS="--appinsight.worker.consumer-group=event-processors --appinsight.worker.consumer-name=worker-main --appinsight.worker.dry-run=false"
else
  WORKER_ARGS=""   # application.yml varsayılanı zaten gölge
fi

start() { # ad jar port ekstra-argümanlar
  local name="$1" jar="$2" port="$3"; shift 3
  if lsof -nP -iTCP:"$port" -sTCP:LISTEN -t >/dev/null 2>&1; then
    echo "  ⏭  $name zaten :$port üzerinde çalışıyor — atlandı"
    return
  fi
  if [ ! -f "$ROOT/$jar" ]; then
    echo "  ✗ $name jar'ı yok: $jar  (önce ./gradlew build -x test)" >&2
    return 1
  fi
  nohup java -jar "$ROOT/$jar" --spring.profiles.active=local "$@" \
    > "$LOG_DIR/$name.log" 2>&1 &
  echo $! > "$LOG_DIR/$name.pid"
  echo "  ▶ $name → :$port  (pid $!)"
}

echo "🚀 Java servisleri — mod: $MODE"
start admin    appinsight-admin/appinsight-admin-service/build/libs/appinsight-admin-service-0.1.0-SNAPSHOT.jar 8080
start realtime appinsight-realtime/build/libs/appinsight-realtime-0.1.0-SNAPSHOT.jar                            3011
start worker   appinsight-funnel-worker/build/libs/appinsight-funnel-worker-0.1.0-SNAPSHOT.jar                  8090 $WORKER_ARGS
[ "$WITH_GCL" = "1" ] && start gcl-bridge appinsight-gcl-bridge/build/libs/appinsight-gcl-bridge-0.1.0-SNAPSHOT.jar 8095

echo "   açılış bekleniyor…"
for i in $(seq 1 30); do
  up=0
  for p in 8080 3011 8090; do lsof -nP -iTCP:$p -sTCP:LISTEN -t >/dev/null 2>&1 && up=$((up+1)); done
  [ "$up" -eq 3 ] && break
  sleep 2
done

echo ""
"$ROOT/scripts/durum.sh"
