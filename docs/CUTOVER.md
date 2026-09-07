# Cutover Runbook — Node → Java

Bu doküman geçişin **nasıl** yapılacağını değil, **hangi sırayla ve neyi doğrulayarak**
yapılacağını anlatır. Her adımın geri alma yolu var; hiçbir adım tek yönlü değil.

Temel ilke: **veri düzlemi tek**. İki sistem aynı PostgreSQL/TimescaleDB/Redis üzerinde çalışır.
Bu yüzden geçiş "veri taşıma" değil, **trafik yönlendirme** işidir — ve geri alınabilir.

---

## Bileşen bazında geçiş sırası

Sıra rastgele değil: her adım bir öncekinin doğrulanmasına dayanıyor ve **risk arttıkça
sona** bırakılıyor.

| # | Adım | Risk | Geri alma |
|---|------|------|-----------|
| 1 | Portal → Java admin (okuma) | Düşük | `VITE_API_URL` eski değere |
| 2 | Portal → Java admin (yazma dahil) | Düşük | Aynı |
| 3 | funnel-worker devri | Orta | Consumer group adını geri al |
| 4 | gcl-bridge devri | Orta | Java köprüsünü durdur, Node'unkini aç |
| 5 | WS ağ geçidi devri | **Yüksek** | SDK'nın WS adresini geri al (sürüm gerektirir) |

---

## Adım 1-2 — Portal yönlendirme

**Yapılacak:** `web/.env` içinde `VITE_API_URL=http://<java-admin>` .

**Neden düşük risk:** Java admin 51/51 ucu yazılmış ve parite doğrulanmış durumda. Portal
yazma işlemlerini de Java üzerinden yapabilir; ikisi aynı veritabanına yazdığı için Node
tarafında görünmeyen bir şey olmaz.

**Doğrulama:**
```bash
./scripts/parity/compare-endpoints.sh <appId>
```
22 kontrolün tamamı yeşil olmalı. Kırmızı varsa yönlendirmeyi yapma.

**Dikkat:** `VITE_WS_URL` bu adımda **değişmez** — Live Feed hâlâ Node'un WS'ine bağlı kalır.
WS devri Adım 5'te.

**Geri alma:** `.env`'i eski değere çevir, portalı yeniden başlat. Anlık.

---

## Adım 3 — funnel-worker devri

Bugün Java worker **gölge modda**: ayrı consumer group (`event-processors-shadow`),
`dry-run: true`, durum anahtarları `shadow:` ön ekli.

**Devir sırası:**

1. **Önce gölgede doğrula.** Java worker'ı `dry-run: true` ile bir süre çalıştır ve karar
   günlüğünü Node'unkiyle karşılaştır:
   ```bash
   grep "funnel.decision" <worker-log> | tail -50
   ```
   Karar dizisi Node'un `Funnel started/step advanced/completed` satırlarıyla aynı olmalı.

2. **Node worker'ını durdur.** Aynı consumer group'a iki tüketici bağlanırsa mesajlar
   PAYLAŞILIR — ikisi birden çalışamaz.

3. **Java'yı devral:**
   ```yaml
   appinsight:
     worker:
       consumer-group: event-processors   # shadow eki kalkar
       consumer-name: worker-main
       dry-run: false
   ```
   Aynı anda `shadow:` ön eki de kalkar (kod `dry-run`'a bakıyor).

**Kritik:** consumer group adı **asla PID bazlı** olmamalı — zombie consumer birikir.
Node'da bu hata bir kez yaşandı, sabit isim kuralı oradan geliyor.

**Geri alma:** Java'yı durdur, config'i `-shadow`'a çevir, Node worker'ını başlat. Devir
sırasında işlenmemiş mesajlar consumer group'un pending listesinde durur, kaybolmaz.

---

## Adım 4 — gcl-bridge devri

**Redis'ten farklı bir tuzak:** Pub/Sub'da aynı subscription'a bağlanan tüketiciler mesajları
**paylaşır**; "ayrı grup" seçeneği yoktur. Bu yüzden gölge karşılaştırma için iki yol var:

- Java için **ayrı bir subscription** aç (aynı topic'e) — ikisi de tüm mesajları görür
- ya da doğrudan devral: Node köprüsünü durdur, Java'yı başlat

**Devir:** Node'un `gclBridge`'ini kapat, Java `appinsight-gcl-bridge`'i başlat. `integrations`
tablosundaki `status` alanı `connected` olmalı; olmuyorsa `last_error` sebebi yazar.

**Geri alma:** Java köprüsünü durdur, Node'u aç. Pub/Sub ack'lenmemiş mesajları yeniden teslim
eder; veri kaybı olmaz.

---

## Adım 5 — WS ağ geçidi devri (en riskli)

**Neden en riskli:** SDK'lar WS adresini **uygulama içinde** taşıyor. Adresi değiştirmek
yeni bir SDK sürümü ve mağaza dağıtımı gerektirir — anında geri alınamaz.

**Önerilen yol: adres değiştirme, portu devral.**

1. Node backend'ini durdur (WS 3001 boşalır)
2. Java realtime'ı `server.port: 3001` ile başlat
3. SDK'lar yeniden bağlanır — `sdk_init` sonrası `pending_insight` kuyruğu boşaltılır,
   bağlantı kaybı sırasında biriken insight'lar teslim edilir

Böylece SDK sürümüne dokunulmaz.

**Doğrulama:** bir cihazla el sıkışma testi:
```
init_ok → config_update  (+ bekleyen varsa pending_insights)
```

**Replika sayısı 1 olmalı.** Bağlantı haritası in-memory; ikinci replika olursa dispatch
yanlış replikaya düşer ve push kaybolur. Ölçekleme gerekirse önce Redis Pub/Sub fan-out'a
geçilmeli (§3.4).

**Geri alma:** Java realtime'ı durdur, Node'u başlat. SDK'lar otomatik yeniden bağlanır
(exponential backoff).

---

## Her adımda izlenecekler

| Ne | Nasıl | Alarm eşiği |
|---|---|---|
| Consumer group gecikmesi | `XINFO GROUPS events:{appId}` → `lag` | > 100 mesaj |
| Teslimat oranı | `insight_deliveries` son 1 saat sayısı | Devir öncesine göre %50 düşüş |
| Pending kuyruğu | `pending_insight:*` anahtar sayısı | Ani artış |
| Hata oranı | Servis logları `ERROR` | Devir öncesine göre artış |

> **Node'da yaşanan olay:** event processor ~12 saat sessizce tüketmeyi bıraktı; API sağlıklı
> görünüyordu, portal normaldi, hiçbir belirti yoktu. Yalnız consumer group gecikmesi
> gösteriyordu. Bu yüzden **lag alarmı** listenin ilk sırasında.

---

## Devir sonrası açık kalan işler

`docs/BACKLOG.md`'de "Cutover sonrası düzeltilecek" başlığı altındakiler — özellikle iki
sistemde birlikte düzeltilmesi gereken `lastSeenAt` hatası. Java tarafında bilerek kopyalandı
ve testle kilitli; Node kapatıldıktan sonra tek sistemde düzeltilip test güncellenecek.
