#!/usr/bin/env bash
#
# YALNIZ Java servislerini durdurur. Node'a, portala ve Docker'a dokunmaz.
#
# Node'un stop.sh'ı Postgres+Redis'i de durdurur; bu script kasıtlı olarak durdurmaz —
# Java'yı yeniden başlatırken altyapının ayakta kalması isteniyor.

set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_DIR="${APPINSIGHT_LOG_DIR:-$ROOT/.run}"

echo "🛑 Java servisleri durduruluyor"
stopped=0
for port in 8080 3011 8090 8095; do
  for pid in $(lsof -nP -iTCP:"$port" -sTCP:LISTEN -t 2>/dev/null); do
    cmd=$(ps -p "$pid" -o comm= 2>/dev/null)
    case "$cmd" in
      *java*)
        kill "$pid" 2>/dev/null && echo "  ✓ :$port kapatıldı (pid $pid)"
        stopped=$((stopped + 1))
        ;;
      *)
        echo "  ⏭  :$port Java değil ($cmd) — atlandı"
        ;;
    esac
  done
done

sleep 2
for port in 8080 3011 8090 8095; do
  for pid in $(lsof -nP -iTCP:"$port" -sTCP:LISTEN -t 2>/dev/null); do
    case "$(ps -p "$pid" -o comm= 2>/dev/null)" in
      *java*) kill -9 "$pid" 2>/dev/null && echo "  ✓ :$port zorla kapatıldı" ;;
    esac
  done
done

rm -f "$LOG_DIR"/*.pid 2>/dev/null
[ "$stopped" -eq 0 ] && echo "  (çalışan Java servisi yoktu)"
echo "  Docker ve Node'a dokunulmadı."
