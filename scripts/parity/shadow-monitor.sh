#!/usr/bin/env bash
#
# Gölge diff izleyici — Node ile Java'nın AYNI olay akışında aynı kararı verip vermediğini
# sürekli karşılaştırır.
#
# Kullanım:
#   ./shadow-monitor.sh                      # tek seferlik kontrol
#   ./shadow-monitor.sh --watch 60           # 60 sn'de bir, Ctrl+C'ye kadar
#   ./shadow-monitor.sh --watch 60 --rest    # REST paritesini de her turda koştur
#
# Önkoşullar:
#   • Java worker GÖLGE modda olmalı (dry-run: true) — aksi hâlde ikisi de yazar,
#     karşılaştırma anlamsızlaşır ve canlı veri bozulur.
#   • İki sistem aynı Redis/PostgreSQL'e bağlı olmalı.
#
# Neyi karşılaştırıyor:
#   1. Consumer group gecikmesi — iki tüketici de akışı takip edebiliyor mu
#   2. funnel_state — ikisinin cihaz/adım durumu aynı mı        (asıl karar sinyali)
#   3. funnel_visit_fired — dedup anahtarları aynı mı
#   4. Teslimat sayısı — Node kaç insight teslim etti
#
# Çıkış kodu: fark bulunursa 1, temizse 0.

set -uo pipefail

DOCKER="${DOCKER_BIN:-/usr/local/bin/docker}"
REDIS_CONTAINER="${REDIS_CONTAINER:-insight_redis}"
PG_CONTAINER="${PG_CONTAINER:-insight_postgres}"
PG_DB="${PG_DB:-insight_platform}"
PG_USER="${PG_USER:-insight}"

WATCH_INTERVAL=0
RUN_REST=0
while [ $# -gt 0 ]; do
  case "$1" in
    --watch) WATCH_INTERVAL="${2:?--watch <saniye>}"; shift 2 ;;
    --rest)  RUN_REST=1; shift ;;
    *) echo "Bilinmeyen argüman: $1" >&2; exit 2 ;;
  esac
done

redis() { $DOCKER exec "$REDIS_CONTAINER" redis-cli "$@" 2>/dev/null; }
psql_q() { $DOCKER exec "$PG_CONTAINER" psql -U "$PG_USER" -d "$PG_DB" -t -A -c "$1" 2>/dev/null; }

# Redis'te `keys` yerine `--scan` kullanılıyor: KEYS komutu tüm anahtar alanını tarayıp
# Redis'i bloklar; canlı sistemde izleme aracı bunu yapmamalı.
scan() { $DOCKER exec "$REDIS_CONTAINER" redis-cli --scan --pattern "$1" 2>/dev/null | sort; }

divergences=0

check_lag() {
  echo "── consumer group gecikmesi ──"
  local app_ids
  app_ids=$(psql_q "SELECT id FROM apps WHERE is_active = true;")

  for app_id in $app_ids; do
    local info
    info=$(redis XINFO GROUPS "events:$app_id" | paste -sd' ' -)
    [ -z "$info" ] && continue
    local short="${app_id:0:8}"

    # Her grup için "name X ... lag N" üçlüsünü ayıkla
    while read -r line; do
      local name lag pending
      name=$(echo "$line" | awk '{print $2}')
      pending=$(echo "$line" | awk '{print $6}')
      lag=$(echo "$line" | awk '{print $NF}')
      local flag=""
      [ "${lag:-0}" -gt 100 ] 2>/dev/null && flag="  ⚠ gecikme yüksek"
      printf "  [%s] %-26s lag=%-6s pending=%-5s%s\n" "$short" "$name" "${lag:-?}" "${pending:-?}" "$flag"
    done <<< "$(echo "$info" | tr ')' '\n' | grep -oE "name [a-z-]+ consumers [0-9]+ pending [0-9]+ last-delivered-id [0-9-]+ entries-read [0-9]* lag [0-9]*")"
  done
}

# funnel_state hash'lerini "funnelId:deviceId=currentStep" satırlarına çevirir.
# Gölge tarafta anahtarlar `shadow:` ön ekli olduğu için ön ek kırpılır — böylece iki taraf
# doğrudan karşılaştırılabilir hâle gelir.
dump_states() {
  local prefix="$1"
  local keys
  keys=$(scan "${prefix}funnel_state:*")
  [ -z "$keys" ] && return 0
  while read -r key; do
    [ -z "$key" ] && continue
    local step
    step=$(redis HGET "$key" current_step)
    echo "${key#"$prefix"}=${step}"
  done <<< "$keys"
}

check_states() {
  echo "── funnel durumu (asıl karar sinyali) ──"
  local node_states java_states
  node_states=$(dump_states "" | sort)
  java_states=$(dump_states "shadow:" | sort)

  local n_count j_count
  n_count=$(echo "$node_states" | grep -c . || true)
  j_count=$(echo "$java_states" | grep -c . || true)
  printf "  Node: %s aktif durum   Java: %s aktif durum\n" "$n_count" "$j_count"

  if [ "$node_states" = "$java_states" ]; then
    echo "  ✓ durumlar aynı"
  else
    echo "  ✗ FARK:"
    diff <(echo "$node_states") <(echo "$java_states") | sed 's/^/      /' | head -20
    divergences=$((divergences + 1))
  fi
}

check_visit_fired() {
  echo "── dedup anahtarları ──"
  local node_keys java_keys
  node_keys=$(scan "funnel_visit_fired:*")
  java_keys=$(scan "shadow:funnel_visit_fired:*" | sed 's/^shadow://')

  if [ "$node_keys" = "$java_keys" ]; then
    printf "  ✓ aynı (%s anahtar)\n" "$(echo "$node_keys" | grep -c . || true)"
  else
    echo "  ✗ FARK:"
    diff <(echo "$node_keys") <(echo "$java_keys") | sed 's/^/      /' | head -20
    divergences=$((divergences + 1))
  fi
}

check_deliveries() {
  echo "── teslimat (son 1 saat) ──"
  local count
  count=$(psql_q "SELECT count(*) FROM insight_deliveries WHERE delivered_at > now() - interval '1 hour';")
  printf "  Node teslimatı: %s\n" "${count:-?}"
  echo "  (gölge modda Java teslimat YAZMAZ — bu sayı yalnız canlı sistemin sağlığıdır)"
}

check_rest() {
  echo "── REST paritesi ──"
  local app_id
  app_id=$(psql_q "SELECT id FROM apps WHERE is_active = true LIMIT 1;")
  if [ -z "$app_id" ]; then
    echo "  (aktif app yok, atlandı)"
    return
  fi
  if "$(dirname "$0")/compare-endpoints.sh" "$app_id" > /tmp/parity-rest.out 2>&1; then
    echo "  ✓ $(tail -1 /tmp/parity-rest.out)"
  else
    echo "  ✗ $(tail -3 /tmp/parity-rest.out | head -1)"
    divergences=$((divergences + 1))
  fi
}

run_once() {
  divergences=0
  echo "════ $(date '+%Y-%m-%d %H:%M:%S') ════"
  check_lag
  check_states
  check_visit_fired
  check_deliveries
  [ "$RUN_REST" = "1" ] && check_rest
  echo
  if [ "$divergences" -eq 0 ]; then
    echo "SONUÇ: fark yok ✓"
  else
    echo "SONUÇ: $divergences kategoride FARK var ✗"
  fi
  echo
}

# Gölge modun açık olduğunu doğrula — kapalıysa karşılaştırma yanıltıcı olur.
if ! curl -sf http://localhost:8090/actuator/health > /dev/null 2>&1; then
  echo "UYARI: Java worker (:8090) yanıt vermiyor — gölge taraf çalışmıyor olabilir." >&2
fi

if [ "$WATCH_INTERVAL" -gt 0 ]; then
  echo "Gölge diff izleyici — her ${WATCH_INTERVAL} sn. Durdurmak için Ctrl+C."
  echo
  while true; do
    run_once
    sleep "$WATCH_INTERVAL"
  done
else
  run_once
  exit $([ "$divergences" -eq 0 ] && echo 0 || echo 1)
fi
