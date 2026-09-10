#!/usr/bin/env bash
#
# Node ↔ Java REST parite karşılaştırması.
#
# İki sunucuya AYNI isteği atar ve yanıtları bayt bayt karşılaştırır. Fark varsa
# JSON'ları biçimlendirip diff'ler — hangi alanın kaydığı doğrudan görünür.
#
# Kullanım:
#   ./compare-endpoints.sh <appId> [nodeUrl] [javaUrl]
#
# Örnek:
#   ./compare-endpoints.sh 164e1f56-7c40-4079-84af-5864c908678a
#
# Önkoşul: iki sunucu da AYNI veritabanına bağlı olmalı. Farklı DB'ye bakarlarsa
# karşılaştırma anlamsızdır (yanıtlar zaten farklı veriden gelir).

set -uo pipefail

APP_ID="${1:?Kullanım: compare-endpoints.sh <appId> [nodeUrl] [javaUrl]}"
NODE="${2:-http://localhost:3000}"
JAVA="${3:-http://localhost:8080}"

pass=0
fail=0
failed_paths=()

check() {
  local label="$1" path="$2"

  local n ns j js
  n=$(curl -s "$NODE$path");  ns=$(curl -s -o /dev/null -w '%{http_code}' "$NODE$path")
  j=$(curl -s "$JAVA$path");  js=$(curl -s -o /dev/null -w '%{http_code}' "$JAVA$path")

  if [ "$n" = "$j" ] && [ "$ns" = "$js" ]; then
    printf "  ✓ %-52s [%s]\n" "$label" "$ns"
    pass=$((pass + 1))
  else
    printf "  ✗ %-52s node=%s java=%s\n" "$label" "$ns" "$js"
    diff <(echo "$n" | python3 -m json.tool 2>/dev/null || echo "$n") \
         <(echo "$j" | python3 -m json.tool 2>/dev/null || echo "$j") | head -20
    fail=$((fail + 1))
    failed_paths+=("$path")
  fi
}

echo "Parite karşılaştırması"
echo "  Node: $NODE"
echo "  Java: $JAVA"
echo "  App : $APP_ID"
echo

echo "── sürüm ──"
check "GET /api/version"                        "/api/version"

echo "── apps ──"
check "GET /apps"                              "/api/v1/apps"
check "GET /apps?page=1&limit=2"               "/api/v1/apps?page=1&limit=2"
check "GET /apps?search=Age"                   "/api/v1/apps?search=Age"
check "GET /apps/{id}"                         "/api/v1/apps/$APP_ID"
check "GET /apps/{id}/sdk-config"              "/api/v1/apps/$APP_ID/sdk-config"
check "GET /apps/{yok} → 404"                  "/api/v1/apps/00000000-0000-0000-0000-000000000000"

echo "── ekranlar / şablonlar / deeplink ──"
check "GET /screens"                           "/api/v1/apps/$APP_ID/screens"
check "GET /payload-templates"                 "/api/v1/apps/$APP_ID/payload-templates"
check "GET /deeplink-pages"                    "/api/v1/apps/$APP_ID/deeplink-pages"

echo "── cihazlar / oturumlar / aktivite ──"
check "GET /devices"                           "/api/v1/apps/$APP_ID/devices"
check "GET /sessions"                          "/api/v1/apps/$APP_ID/sessions"
check "GET /activity"                          "/api/v1/apps/$APP_ID/activity"
check "GET /activity?limit=5&offset=1"         "/api/v1/apps/$APP_ID/activity?limit=5&offset=1"

echo "── funnel / insight ──"
check "GET /funnels"                           "/api/v1/apps/$APP_ID/funnels"
check "GET /insights"                          "/api/v1/apps/$APP_ID/insights"

echo "── entegrasyon / gcl / member ──"
check "GET /integrations"                      "/api/v1/apps/$APP_ID/integrations"
check "GET /gcl-queries"                       "/api/v1/apps/$APP_ID/gcl-queries"
check "GET /members"                           "/api/v1/apps/$APP_ID/members"

echo "── hata yolları ──"
check "GET /bilinmeyen-route → 404"            "/api/v1/bilinmeyen-route"

# Veriye bağlı uçlar: kayıt varsa ilkini alıp karşılaştır
FUNNEL_ID=$(curl -s "$NODE/api/v1/apps/$APP_ID/funnels" \
  | python3 -c "import sys,json;d=json.load(sys.stdin).get('data',[]);print(d[0]['id'] if d else '')" 2>/dev/null)
if [ -n "$FUNNEL_ID" ]; then
  echo "── funnel geçmişi ──"
  check "GET /funnels/{id}/history"            "/api/v1/apps/$APP_ID/funnels/$FUNNEL_ID/history"
  check "GET /funnels/{id}/history/devices"    "/api/v1/apps/$APP_ID/funnels/$FUNNEL_ID/history/devices"
fi

SESSION_ID=$(curl -s "$NODE/api/v1/apps/$APP_ID/sessions" \
  | python3 -c "import sys,json;d=json.load(sys.stdin).get('data',[]);print(d[0]['id'] if d else '')" 2>/dev/null)
if [ -n "$SESSION_ID" ]; then
  check "GET /sessions/{id}"                   "/api/v1/apps/$APP_ID/sessions/$SESSION_ID"
fi

echo
echo "SONUÇ: $pass geçti, $fail kaldı"
if [ "$fail" -gt 0 ]; then
  echo "Farklı uçlar:"
  printf '  %s\n' "${failed_paths[@]}"
  exit 1
fi
