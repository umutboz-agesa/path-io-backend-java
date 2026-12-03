#!/usr/bin/env bash
#
# Java servislerini ayağa kaldırır — her ortamda aynı komutla.
#
#   ./scripts/java-start.sh                      # local, gölge mod
#   ./scripts/java-start.sh --env dev            # dev ortamı (scripts/env/dev.env)
#   ./scripts/java-start.sh --mode live          # canlı mod
#   ./scripts/java-start.sh --only admin,worker  # yalnız seçilen servisler
#   ./scripts/java-start.sh --with-gcl
#   ./scripts/java-start.sh --no-portal          # web portalı başlatma
#
# Ortam ayarları scripts/env/<env>.env dosyasından okunur. Bağlantı bilgileri
# uygulamaya ORTAM DEĞİŞKENİ olarak geçer; application.yml her ortamda aynıdır.
#
# Gölge mod : ayrı consumer group + dry-run. Okur, hesaplar, YAZMAZ. Node ile paralel.
# Canlı mod : Node'un grubunu devralır ve yazar. Node worker'ı kapalı olmalı.

set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

ENV_NAME="local"
MODE=""
WITH_GCL=0
ONLY=""
PORTAL_OVERRIDE=""

while [ $# -gt 0 ]; do
  case "$1" in
    --env)      ENV_NAME="${2:?--env bir değer istiyor}"; shift 2 ;;
    --mode)     MODE="${2:?--mode shadow|live}";          shift 2 ;;
    --only)     ONLY="${2:?--only admin,realtime,worker,gcl}"; shift 2 ;;
    --with-gcl) WITH_GCL=1; shift ;;
    --with-portal) PORTAL_OVERRIDE=1; shift ;;
    --no-portal)   PORTAL_OVERRIDE=0; shift ;;
    shadow|live) MODE="$1"; shift ;;                       # kısa yol
    -h|--help)  sed -n '2,20p' "$0"; exit 0 ;;
    *) echo "Bilinmeyen argüman: $1" >&2; exit 2 ;;
  esac
done

# ── Ortam dosyası ────────────────────────────────────────────────────────────
ENV_FILE="$ROOT/scripts/env/${ENV_NAME}.env"
if [ ! -f "$ENV_FILE" ]; then
  echo "✗ Ortam dosyası yok: scripts/env/${ENV_NAME}.env" >&2
  [ -f "$ROOT/scripts/env/${ENV_NAME}.env.example" ] && \
    echo "  Şablondan oluştur:  cp scripts/env/${ENV_NAME}.env.example scripts/env/${ENV_NAME}.env" >&2
  exit 1
fi
set -a; . "$ENV_FILE"; set +a

SPRING_PROFILE="${SPRING_PROFILE:-$ENV_NAME}"
MODE="${MODE:-${WORKER_MODE:-shadow}}"
LOG_DIR="${APPINSIGHT_LOG_DIR:-$ROOT/.run/$ENV_NAME}"
mkdir -p "$LOG_DIR"

echo "🚀 Java servisleri"
echo "   ortam : $ENV_NAME  (profil: $SPRING_PROFILE)"
echo "   mod   : $MODE"
echo "   veri  : ${DB_USER:-?}@${DB_HOST:-?}:${DB_PORT:-?}/${DB_NAME:-?}  ·  redis ${REDIS_HOST:-?}:${REDIS_PORT:-?}"
echo ""

# ── Ön koşullar ──────────────────────────────────────────────────────────────
if [ "${REQUIRE_DOCKER:-false}" = "true" ]; then
  for c in insight_postgres insight_redis; do
    if [ "$(docker inspect -f '{{.State.Running}}' "$c" 2>/dev/null)" != "true" ]; then
      echo "✗ $c çalışmıyor." >&2
      echo "  docker compose -f ../backend/docker-compose.yml up -d" >&2
      exit 1
    fi
  done
fi

# TCP erişilebilirlik — yanlış host/port ile açılıp 30 sn sonra patlamaktansa şimdi söylesin
probe() { nc -z -G 3 "$1" "$2" 2>/dev/null || nc -z -w 3 "$1" "$2" 2>/dev/null; }
for pair in "${DB_HOST:-localhost}:${DB_PORT:-5432}:PostgreSQL" "${REDIS_HOST:-localhost}:${REDIS_PORT:-6379}:Redis"; do
  h="${pair%%:*}"; rest="${pair#*:}"; p="${rest%%:*}"; label="${rest#*:}"
  if ! probe "$h" "$p"; then
    echo "✗ $label erişilemiyor: $h:$p" >&2
    exit 1
  fi
done

# ── Canlı mod güvenlik kilidi ────────────────────────────────────────────────
if [ "$MODE" = "live" ]; then
  if lsof -nP -iTCP:3000 -sTCP:LISTEN -t >/dev/null 2>&1; then
    echo "✗ CANLI MOD REDDEDİLDİ — Node (:3000) bu makinede ayakta." >&2
    echo "  İkisi birden yazarsa ekran olayları ve funnel durumu çiftlenir." >&2
    echo "  Node'u durdur (bash ../stop.sh) ya da --mode shadow kullan." >&2
    exit 1
  fi
  WORKER_ARGS="--appinsight.worker.consumer-group=event-processors --appinsight.worker.consumer-name=worker-main --appinsight.worker.dry-run=false --appinsight.worker.gcl-consumer-group=gcl-matchers --appinsight.worker.gcl-consumer-name=gcl-main"
  echo "⚠  CANLI MOD — Java yazacak ve push gönderecek."
  echo ""
else
  WORKER_ARGS=""
fi

# ── Java 21 çalışma zamanı ──────────────────────────────────────────────────
# Jar'lar Java 21 ile derleniyor (Gradle toolchain JDK'yı kendisi indiriyor), ama
# `java` PATH'te 17 olabilir. O zaman servis UnsupportedClassVersionError ile ölür
# ve script yalnız "sağlıklı olmadı" der — sebebi log'un dibinde kalır.
# Burada sürüm ÖNCEDEN doğrulanıyor; 21 değilse Gradle'ın indirdiği JDK aranıyor.
java_major() { "$1" -version 2>&1 | head -1 | sed -E 's/.*"([0-9]+).*/\1/'; }

JAVA_BIN="${JAVA_BIN:-$(command -v java)}"
if [ -z "$JAVA_BIN" ] || [ "$(java_major "$JAVA_BIN")" != "21" ]; then
  FOUND=""
  for cand in "$HOME"/.gradle/jdks/*/*/Contents/Home/bin/java "$HOME"/.gradle/jdks/*/*/bin/java \
              /Library/Java/JavaVirtualMachines/*/Contents/Home/bin/java; do
    [ -x "$cand" ] || continue
    if [ "$(java_major "$cand")" = "21" ]; then FOUND="$cand"; break; fi
  done
  if [ -z "$FOUND" ]; then
    echo "✗ Java 21 bulunamadı (PATH'teki: $(java_major "${JAVA_BIN:-java}" 2>/dev/null || echo yok))." >&2
    echo "  Jar'lar Java 21 ile derleniyor. JDK 21 kurun ya da JAVA_BIN=<yol> verin." >&2
    echo "  Gradle bir kez derlerse JDK'yı kendisi indirir: ./gradlew build -x test" >&2
    exit 1
  fi
  JAVA_BIN="$FOUND"
  echo "   java  : $JAVA_BIN  (PATH'teki sürüm 21 değil)"
fi

wanted() { [ -z "$ONLY" ] && return 0; case ",$ONLY," in *",$1,"*) return 0 ;; *) return 1 ;; esac; }

# Çalışan worker istenen modda mı? Port doluysa servis atlanıyor; mod isteği
# sessizce düşerse kullanıcı canlı sandığı sistemi gölgede çalıştırır.
#
# YALNIZ bu ortamın portuna bakar — aynı makinede başka ortamların worker'ları
# (ör. dev :18090) çalışıyor olabilir, onlar bu kararı etkilememeli.
check_running_mode() {
  local port="${WORKER_PORT:-8090}" pid running_args running_mode
  pid=$(lsof -nP -iTCP:"$port" -sTCP:LISTEN -t 2>/dev/null | head -1)
  [ -z "$pid" ] && return 0

  running_args=$(ps -p "$pid" -o command= 2>/dev/null)
  case "$running_args" in *appinsight-funnel-worker*) ;; *) return 0 ;; esac

  running_mode="shadow"
  echo "$running_args" | grep -q "dry-run=false" && running_mode="live"

  if [ "$running_mode" != "$MODE" ]; then
    echo "" >&2
    echo "✗ :$port üzerindeki worker '$running_mode' modunda, sen '$MODE' istedin." >&2
    echo "  Port dolu olduğu için servis atlanır ve mod isteğin UYGULANMAZ." >&2
    echo "" >&2
    echo "  Önce durdur:  ./scripts/java-stop.sh --env $ENV_NAME" >&2
    echo "  Sonra:        ./scripts/java-start.sh --mode $MODE --env $ENV_NAME" >&2
    exit 1
  fi
}
check_running_mode

start() { # ad jar port ekstra
  local name="$1" jar="$2" port="$3"; shift 3
  wanted "$name" || return 0
  if lsof -nP -iTCP:"$port" -sTCP:LISTEN -t >/dev/null 2>&1; then
    echo "  ⏭  $name zaten :$port üzerinde çalışıyor"
    return 0
  fi
  if [ ! -f "$ROOT/$jar" ]; then
    echo "  ✗ $name jar'ı yok — önce ./gradlew build -x test" >&2
    return 1
  fi
  SERVER_PORT="$port" nohup "$JAVA_BIN" -jar "$ROOT/$jar" \
      --spring.profiles.active="$SPRING_PROFILE" "$@" \
      > "$LOG_DIR/$name.log" 2>&1 &
  echo $! > "$LOG_DIR/$name.pid"
  echo "  ▶ $name → :$port  (pid $!)"
}

start admin    appinsight-admin/appinsight-admin-service/build/libs/appinsight-admin-service-0.1.0-SNAPSHOT.jar "${ADMIN_PORT:-8080}"
start realtime appinsight-realtime/build/libs/appinsight-realtime-0.1.0-SNAPSHOT.jar                            "${REALTIME_PORT:-3011}"
start worker   appinsight-funnel-worker/build/libs/appinsight-funnel-worker-0.1.0-SNAPSHOT.jar                  "${WORKER_PORT:-8090}" $WORKER_ARGS
if [ "$WITH_GCL" = "1" ]; then
  start gcl appinsight-gcl-bridge/build/libs/appinsight-gcl-bridge-0.1.0-SNAPSHOT.jar "${GCL_PORT:-8095}"
fi

# ── Web portal ───────────────────────────────────────────────────────────────
# Portal Node reposunda (../web) ve React uygulaması — dönüşüm kapsamı dışında.
# Burada başlatılmasının tek nedeni tek komutla tam ortam ayağa kalksın diye.
# dev/test/prod'da portal ayrı deploy edilir: o ortam dosyalarında START_PORTAL=false.
START_PORTAL="${PORTAL_OVERRIDE:-${START_PORTAL:-false}}"
PORTAL_PORT="${PORTAL_PORT:-5173}"
PORTAL_DIR="${PORTAL_DIR:-$ROOT/../web}"

if [ "$START_PORTAL" = "true" ] || [ "$START_PORTAL" = "1" ]; then
  if lsof -nP -iTCP:"$PORTAL_PORT" -sTCP:LISTEN -t >/dev/null 2>&1; then
    echo "  ⏭  portal zaten :$PORTAL_PORT üzerinde çalışıyor"
  elif [ ! -d "$PORTAL_DIR/node_modules" ]; then
    echo "  ✗ portal bağımlılıkları yok — cd $PORTAL_DIR && npm install" >&2
  else
    NODE_BIN="$(command -v node || echo /opt/homebrew/bin/node)"
    # Arka plana atma en üst seviyede: $! doğru PID'i versin ve alt kabuk
    # scriptin çıkışını geciktirmesin. stdin /dev/null — vite tuş dinlemesin.
    ( cd "$PORTAL_DIR" && exec "$NODE_BIN" node_modules/.bin/vite --port "$PORTAL_PORT" ) \
        > "$LOG_DIR/portal.log" 2>&1 < /dev/null &
    portal_pid=$!
    echo "$portal_pid" > "$LOG_DIR/portal.pid"
    disown "$portal_pid" 2>/dev/null || true
    echo "  ▶ portal → :$PORTAL_PORT  (pid $portal_pid)"
  fi
fi

# ── Sağlık bekle ─────────────────────────────────────────────────────────────
echo "   sağlık kontrolü…"
ok=1
for entry in "admin:${ADMIN_PORT:-8080}" "realtime:${REALTIME_PORT:-3011}" "worker:${WORKER_PORT:-8090}"; do
  name="${entry%%:*}"; port="${entry##*:}"
  wanted "$name" || continue
  for i in $(seq 1 40); do
    [ "$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$port/actuator/health" 2>/dev/null)" = "200" ] && break
    sleep 2
    if [ "$i" -eq 40 ]; then
      echo "  ✗ $name 80 sn içinde sağlıklı olmadı — $LOG_DIR/$name.log" >&2
      ok=0
    fi
  done
done
if [ "$START_PORTAL" = "true" ] || [ "$START_PORTAL" = "1" ]; then
  for i in $(seq 1 20); do
    [ "$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$PORTAL_PORT" 2>/dev/null)" = "200" ] && break
    sleep 1
    [ "$i" -eq 20 ] && { echo "  ✗ portal 20 sn içinde yanıt vermedi — $LOG_DIR/portal.log" >&2; ok=0; }
  done
fi
[ "$ok" = "1" ] && echo "   ✓ hepsi sağlıklı"

echo ""
"$ROOT/scripts/durum.sh"
