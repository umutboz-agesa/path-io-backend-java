#!/usr/bin/env bash
#
# Hangi ortam ayakta? Node mu, Java mı, ikisi birden mi?
#
# İki sistemin REST yanıtları bayt bayt AYNI olduğu için gövdeye bakarak ayırt
# edilemez — parite hedefi bu. Ayırt etmenin güvenilir yolları:
#   1. Portu hangi SÜRECİN tuttuğu (node / java)
#   2. /actuator/health — yalnız Java yanıtlar
#   3. Helmet güvenlik başlıkları — yalnız Node gönderir
#   4. Redis consumer group'larında hangi tüketicinin CANLI olduğu

set -uo pipefail

RED=$'\033[31m'; GRN=$'\033[32m'; YLW=$'\033[33m'; DIM=$'\033[2m'; RST=$'\033[0m'

port_owner() { # port → "node" | "java" | "" 
  local pid; pid=$(lsof -nP -iTCP:"$1" -sTCP:LISTEN -t 2>/dev/null | head -1)
  [ -z "$pid" ] && return
  case "$(ps -p "$pid" -o comm= 2>/dev/null)" in
    *java*) echo "java" ;;
    *node*) echo "node" ;;
    *)      echo "?" ;;
  esac
}

row() { # etiket port beklenen
  local label="$1" port="$2" expect="$3"
  local owner; owner=$(port_owner "$port")
  if [ -z "$owner" ]; then
    printf "  %-22s :%-5s ${DIM}kapalı${RST}\n" "$label" "$port"
  elif [ "$owner" = "$expect" ]; then
    printf "  %-22s :%-5s ${GRN}✓ açık${RST}  ${DIM}(%s)${RST}\n" "$label" "$port" "$owner"
  else
    printf "  %-22s :%-5s ${YLW}⚠ açık ama %s tutuyor${RST}\n" "$label" "$port" "$owner"
  fi
}

echo ""
echo "═══ ALTYAPI ═══"
for c in insight_postgres insight_redis; do
  st=$(docker inspect -f '{{.State.Status}}' "$c" 2>/dev/null || echo "yok")
  if [ "$st" = "running" ]; then printf "  %-22s ${GRN}✓ %s${RST}\n" "$c" "$st"
  else printf "  %-22s ${RED}✗ %s${RST}\n" "$c" "$st"; fi
done

echo ""
echo "═══ NODE (kaynak sistem) ═══"
row "API"        3000 node
row "WebSocket"  3001 node
row "Portal"     5173 node

# Portal React; hangi backend'e konuştuğu web/.env'deki VITE_API_URL ile belirlenir.
WEB_ENV="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/web/.env"
if [ -f "$WEB_ENV" ]; then
  api_url=$(grep -E '^VITE_API_URL=' "$WEB_ENV" | cut -d= -f2-)
  ws_url=$(grep -E '^VITE_WS_URL=' "$WEB_ENV" | cut -d= -f2-)
  case "$api_url" in
    *:3000*) target="${YLW}Node${RST}" ;;
    *:8080*|*:18080*) target="${GRN}Java${RST}" ;;
    *) target="${DIM}?${RST}" ;;
  esac
  printf "    ${DIM}└ API %s → %b   ${DIM}WS %s${RST}\n" "${api_url:-?}" "$target" "${ws_url:-?}"
fi

echo ""
echo "═══ JAVA (hedef sistem) ═══"
row "admin"      8080 java
row "realtime"   3011 java
row "funnel-worker" 8090 java
row "gcl-bridge" 8095 java

echo ""
echo "═══ PARMAK İZİ — port :8080 ve :3000 kime ait ═══"
for pair in "3000:Node bekleniyor" "8080:Java bekleniyor"; do
  p="${pair%%:*}"; note="${pair##*:}"
  if ! lsof -nP -iTCP:"$p" -sTCP:LISTEN -t >/dev/null 2>&1; then
    printf "  :%-5s ${DIM}kapalı${RST}  ${DIM}(%s)${RST}\n" "$p" "$note"; continue
  fi
  hdr=$(curl -sI "http://localhost:$p/api/v1/apps" 2>/dev/null)
  act=$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$p/actuator/health" 2>/dev/null)
  if echo "$hdr" | grep -qi "x-frame-options"; then
    printf "  :%-5s ${YLW}NODE${RST}  ${DIM}helmet başlıkları var · actuator=%s${RST}\n" "$p" "$act"
  elif [ "$act" = "200" ]; then
    printf "  :%-5s ${GRN}JAVA${RST}  ${DIM}actuator=200 · helmet başlığı yok${RST}\n" "$p"
  else
    printf "  :%-5s ${DIM}belirsiz${RST}\n" "$p"
  fi
done

echo ""
echo "═══ OLAY İŞLEME — hangi tüketici CANLI ═══"
key=$(docker exec insight_redis redis-cli --scan --pattern 'events:*' 2>/dev/null | head -1)
if [ -z "$key" ]; then
  echo "  (events akışı yok)"
else
  printf "  ${DIM}örnek akış: %s${RST}\n" "$key"
  # Grupları SABİT listeden değil, Redis'ten keşfet: ortam başına ayrı grup
  # açılabiliyor (event-processors-dev gibi), sabit liste onları kaçırır.
  groups=$(docker exec insight_redis redis-cli --no-raw XINFO GROUPS "$key" 2>/dev/null \
           | grep -A1 '"name"' | grep -v '"name"' | grep -v '^--' \
           | sed 's/.*"\(.*\)"/\1/')
  if [ -z "$groups" ]; then
    echo "    (grup yok)"
  fi
  for grp in $groups; do
    case "$grp" in
      *-shadow|*-dev|*-test) tag="${DIM}Java · gölge (yazmıyor)${RST}" ;;
      *)                     tag="${YLW}canlı yazıyor${RST}" ;;
    esac
    docker exec insight_redis redis-cli XINFO CONSUMERS "$key" "$grp" 2>/dev/null \
      | paste - - - - - - - - \
      | while read -r _ cname _ pend _ idle _ _; do
          if [ "${idle:-999999}" -lt 30000 ] 2>/dev/null; then
            printf "    %-26s ${GRN}● CANLI${RST}  %-14s idle=%-9s pending=%-3s %b\n" "$grp" "$cname" "$idle" "$pend" "$tag"
          else
            printf "    %-26s ${RED}○ DURMUŞ${RST} %-14s idle=%-9s pending=%-3s %b\n" "$grp" "$cname" "$idle" "$pend" "$tag"
          fi
        done
  done
fi

echo "═══ JAVA WORKER MODU ═══"
# Modu Redis'ten OKUMA: cutover'da Java da 'worker-main' adını kullanacak, yani
# tüketici adından ayırt edilemez. Kaynak, Java sürecinin kendi argümanları.
jproc=$(ps -Ao pid=,command= | grep "[a]ppinsight-funnel-worker.*\.jar" | head -1)
if [ -z "$jproc" ]; then
  echo "  ${DIM}worker çalışmıyor${RST}"
  JAVA_LIVE=0
elif echo "$jproc" | grep -q "dry-run=false"; then
  echo "  ${YLW}● CANLI${RST} — Java yazıyor ve push gönderiyor"
  JAVA_LIVE=1
else
  echo "  ${GRN}● GÖLGE${RST} — okur, hesaplar, ${DIM}yazmaz ve push göndermez${RST}"
  JAVA_LIVE=0
fi

echo ""
echo "═══ UYARILAR ═══"
warn=0
node_up=0
lsof -nP -iTCP:3000 -sTCP:LISTEN -t >/dev/null 2>&1 && node_up=1

if [ "$JAVA_LIVE" = "1" ] && [ "$node_up" = "1" ]; then
  printf "  ${RED}✗ ÇİFT YAZMA${RST} — Java canlı modda VE Node ayakta. Veri çiftlenir.\n"
  printf "    ${DIM}Birini durdur: bash stop.sh  ya da  ./scripts/java-down.sh${RST}\n"
  warn=1
fi

nidle=$(docker exec insight_redis redis-cli XINFO CONSUMERS "$key" event-processors 2>/dev/null \
        | paste - - - - - - - - | awk '{print $6}' | head -1)
if [ "$node_up" = "1" ] && [ -n "${nidle:-}" ] && [ "${nidle:-0}" -gt 300000 ] 2>/dev/null; then
  printf "  ${YLW}⚠ Node tüketicisi %s ms sessiz${RST} — worker durmuş olabilir (bilinen hata).\n" "$nidle"
  warn=1
fi

if [ "$node_up" = "0" ] && [ "$JAVA_LIVE" = "0" ] && [ -n "$jproc" ]; then
  printf "  ${YLW}⚠ Kimse yazmıyor${RST} — Node kapalı, Java gölgede. Olaylar işlenmiyor.\n"
  warn=1
fi

[ "$warn" -eq 0 ] && printf "  ${GRN}✓ sorun görünmüyor${RST}\n"
echo ""
