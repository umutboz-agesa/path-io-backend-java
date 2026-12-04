# Backlog — bekleyen işler

Fazlar ilerlerken kenara konan, unutulmaması gereken maddeler.

---

## ✅ Faz 1'den kalan 3 uç — TAMAMLANDI (Faz 4 ile)

`funnels/:id/restart`, `insights/:id/send` ve `data-push` yazıldı; admin servisi **51/51**.
Üçü de WS gönderimini realtime servisine Feign ile devrediyor. Canlı doğrulandı: bağlı cihaz
sırasıyla `force_clear_optout`, `insight_push` ve `data_push` aldı.

---

## ✅ `filter` hedef tipi — TAMAMLANDI (commit 8923fe6)

`insightEngine.resolveTargetDevices` Node'da beş hedef tipi destekliyor: `all`, `platform`,
`device`, `devices`, `filter`. Beşi de portlandı — `filter` dalı `InsightEngine.java:294`'te,
`devicesByFilter` ile DB'den seçim yapıyor.

`filter` diğerlerinden ayrı davranıyor ve kodda öyle belgelendi: **bağlı olma şartı yok**,
platform/osVersion/appVersion ön ek eşleşmesiyle DB'den seçiyor. Diğer dört tip yalnız o an
açık WS bağlantısı olan cihazları döndürüyor.

`pushService` (`data_push` yolu) `filter`'ı desteklemiyor — **Node'da da desteklemiyor**
(`pushService.ts` yalnız all/platform/device/devices). Parite korunuyor.

---

## ✅ `/api/version` — EKLENDİ (2026-09-10)

Node'da `server.ts:57`'de tanımlı, Java portunda **yoktu**. Test ortamı ayağa kaldırılırken
fark edildi.

Neden 51/51 parite sayımında görünmedi: bu uç `/api/v1` prefix'i **altında değil**, ayrı
kayıtlı bir route. Controller taraması `/api/v1` altındaki uçları saydığı için kapsam dışında
kaldı; `compare-endpoints.sh` de bu yolu hiç test etmiyordu.

**Etkisi düşük:** portal bu ucu çağırmıyor (`web/src` altında referans yok). Yine de
CLAUDE.md sürüm kontrol ucu olarak belgeliyor — izleme ya da smoke test çağırabilir.

Yapılanlar:
* `VersionController` yazıldı. Alan sırası (`api`, `backend`, `env`) Node'unkiyle aynı tutuldu
  — parite karşılaştırması bayt bayt diff'lediği için sıra da farka girer; bu yüzden
  `LinkedHashMap`, `Map.of` değil.
* Değerler yapılandırmadan geliyor, varsayılanlar Node'un döndürdükleriyle aynı — paralel
  çalışmada iki sistem bu uçta ayrışmıyor.
* `compare-endpoints.sh`'e eklendi (22 kontrol, hepsi geçiyor).

Doğrulandı: `{"api":"v1","backend":"1.0.0","env":"development"}` — Node ile bayt bayt aynı.

---

## ✅ GCL funnel tüketicisi — EKSİKTİ, YAZILDI (2026-09-15)

Faz 5 "gcl-bridge tamamlandı" diye kapatılmıştı ama **yalnız köprü yarısı** yapılmıştı.
Zincirin ortası kopuktu:

| Parça | Durum (bulgu anında) |
|---|---|
| `gcl-bridge` — Pub/Sub → `ext_events` | vardı, çalışıyordu |
| `GclFunnelMatcher` — eşleştirme mantığı | vardı, birim testi de vardı |
| **`ext_events` akışını okuyan tüketici** | **YOKTU** |

`GclFunnelMatcher` üretim kodunda hiçbir yerden çağrılmıyordu — yalnız kendi testinden.
Sonuç: GCL sorgu eşleşmeleri `gcl_query_hits`'e yazılıyordu (portal Query History doluyordu)
ama **hiçbir GCL funnel'ı tetiklenemiyordu**.

Neden gözden kaçtı: endpoint paritesi (22 kontrol) ve 75 birim testi bu yola hiç dokunmuyor.
Ancak canlı GCL verisiyle uçtan uca denenince ortaya çıktı.

Yazılanlar:
* `GclStreamConsumer` — `ext_events:{appId}`, grup `gcl-matchers` / tüketici `gcl-main`
  (gölgede `-shadow`). Node gibi gruba **kuyruktan** (`$`) başlıyor: akışta 340 binden fazla
  mesaj var, yeniden başlatmada backlog işlenirse saatler sürer ve geçmiş olaylar için insight
  tetiklenir. Hata olsa bile ACK'liyor (Node: "ACKing to prevent backlog").
* `FunnelMatchingService.matchGclEvent` — yalnız `source: "gcl"` adımı olan funnel'ları
  değerlendiriyor; kanonik ekran çözümlemesi ve `appeared` özel durumu YOK (Node'da da yok).
* `FunnelDecision.gclData` — insight şablonlarındaki interpolasyon için GCL payload'ları
  karar ile birlikte taşınıyor. 16 mevcut çağrı noktası değişmesin diye 8 parametreli yapıcı
  bırakıldı.
* `ActiveAppProvider` — app listesi çözümlemesi iki tüketicinin ortak kaynağına taşındı;
  ikisi aynı listeyi görmeli.

Doğrulandı (canlı, canlı modda): sentetik GCL olayı → `FUNNEL_COMPLETED funnel=0469eabd
device=56A069DC step=1/1` → Feign dispatch → insightEngine → teslimat kaydı oluştu.
Test verisi sonrasında temizlendi.

---

## 🔸 GitHub push borcu — ERTELENDİ (2026-12-05)

Üç repoda da commit'ler yerelde duruyor. Çalışan ortam bunları içeriyor; eksik olan
tek şey uzak repolarda olmamaları.

| Repo | Bekleyen | İçinde ne var |
|---|---|---|
| `path-io-backend-java` | 18 commit | GCL funnel tüketicisi, iki WebSocket düzeltmesi, `/api/version`, sürüm operatörleri, java-start/stop scriptleri |
| `path-io-platform-node` | 6 commit | Portal sürüm ölçütü arayüzü, iOS entegrasyon dokümanı, doküman tutarsızlık düzeltmeleri |
| `app-insight-ios-sdk` | 2 commit + **v1.5.1 etiketi** | Aksiyon sonrası opt-out sunucu kararına bağlandı; README ekran adı örnekleri düzeltildi |

**En kritiği SDK:** v1.5.1 push edilmeden uygulama yeni SDK'yı çekemez, dolayısıyla
"her seferinde göster" ayarı cihazda tam çalışmaz (sunucu tarafı hazır, SDK yerel
opt-out yazmaya devam ediyor).

Push komutu — kimlik değiştirme gerekiyor:

```bash
gh auth switch --user umutboz-agesa
git -c credential.helper= -c credential.helper='!gh auth git-credential' push origin main
# SDK için ayrıca:  --tags
gh auth switch --user umutboz
```

Not: `path-io-platform-node` reposunun `.git/config` dosyasında düz metin (süresi
dolmuş) bir PAT duruyor — push öncesi temizlenmeli.

---

## Faz 0'dan kalanlar (altyapı erişimi bekliyor)

Kod tarafında yapılacak bir şey yok; üçü de dış sistem erişimi istiyor.

| # | Madde | Ne gerekiyor | Not |
|---|-------|--------------|-----|
| 1 | Jenkins pipeline'ını gerçekten çalıştır | Jenkins erişimi + `REGISTRY` credential'ı | `Jenkinsfile` yazıldı ama hiç koşmadı. İlk koşuda `junit` adımının test XML yolunu bulduğu doğrulanmalı. |
| 2 | Bitbucket external config bağlantısı | Bitbucket repo + Spring Cloud Config veya dosya montajı | Şu an yalnız `application-{profile}.yml` var. DB/Redis/GCP kimlikleri buradan gelecek. |
| 3 | OpenShift'e deploy | `oc` erişimi + `maf-applications` reposunda Deployment/Service/Route/ConfigMap | Faz 0'ın "pipeline uçtan uca çalışıyor" bitiş kriteri buna bağlı. |

**Neden bekliyor:** üçü de kurumsal altyapıya erişim gerektiriyor, yerelde taklit edilemez.
Docker image'ın çalıştığı yerelde kanıtlandı (container ayağa kalktı, yanıtı Node ile bayt bayt
aynı) — yani deploy hattının kod tarafı hazır.

---

## ✅ Şema kayması — ÇÖZÜLDÜ (onay alındı, uygulandı)

**Sonuç:** boş bir veritabanında `npm run db:migrate` artık canlı şemayla **birebir aynı**
sonucu üretiyor — 143 kolon ve 31 index, kolon/index düzeyinde farksız.

Yapılanlar (Node repo'su):

| # | İş |
|---|-----|
| 1 | `meta/_journal.json` 5 kayıttan **15**'e tamamlandı. `0008`'in zaman damgası diğerlerinden eskiydi (May 2025 vs Apr 2026), migrator onu "zaten uygulanmış" sayıp atlıyordu; artan sıraya çekildi. |
| 2 | `0009`, `0010`, `0011` idempotent yapıldı (`IF NOT EXISTS`; `0010`'daki eski kolon dönüşümü `DO`/`EXECUTE` bloğuna alındı). |
| 3 | `0013_screen_events_session_id.sql` eklendi — `session_id` kolonu + iki index. |
| 4 | `0014_schema_baseline_sync.sql` eklendi — hiçbir dosyada olmayan `sessions` ve `payload_templates` tabloları, `apps.bundle_id → bundle_ids` dönüşümü, `insights.display/data/template_id/scheduled_at`, `insight_deliveries.action_clicked_at`, sessions index'leri. |

Doğrulama:
* Boş DB'de migrate → canlı şemayla diff **boş** (kolonlar ve index'ler).
* Canlı DB'de migrate → **veri değişmedi** (apps=7, funnels=10, insights=11, devices=10,
  sessions=121, screens=58, deliveries=31 — öncesi/sonrası aynı), ledger 4 → 15 kayda çıktı.
* Migration sonrası Node ↔ Java paritesi yeniden koşuldu: 35 uç, hepsi aynı.

Java test fixture'ları `scripts/sync-migrations.sh` ile tazelendi (15 dosya).

---

## Eski kayıt — bulgunun ayrıntısı (arşiv)

### 🔴 Şema kayması — migration'lar gerçek şemayı üretmiyordu

**Faz 2'de kesişti** (eventProcessor `screen_events`'e `session_id` yazıyor) ve incelenince
sorun tek kolondan çok daha büyük çıktı.

### Bulgu 1 — Drizzle journal'ı 13 migration'ın yalnız 5'ini izliyor

`migrate.ts` drizzle'ın migrator'ını kullanıyor; migrator **`meta/_journal.json`'daki kayıtları**
uygular, klasördeki .sql dosyalarını değil.

| | Sayı |
|---|---|
| Klasördeki .sql dosyası | 13 |
| Journal'da kayıtlı | 5 |
| Veritabanına uygulanmış (`drizzle.__drizzle_migrations`) | 4 |

İzlenmeyen 8 migration: `0004_funnel_expires_at`, `0005_history_tracking`,
`0006_funnel_trigger_mode`, `0007_deeplink_pages`, `0009_gcl_queries`,
`0010_insight_target_screens`, `0011_insight_gcl_data_step`, `0012_app_members`.

**Sonuç:** sıfır bir veritabanında `npm run db:migrate` çalıştırıldığında ortaya çıkan şemada
`funnels.expires_at`/`starts_at`/`trigger_mode`, `deeplink_pages`, `gcl_queries`,
`gcl_query_hits`, `app_members`, `insights.target_screens`, `insights.gcl_data_step`
**bulunmaz**. Yani test/prod ilk kurulumu bozuk şema üretir.

### Bulgu 2 — Hiçbir dosyada olmayan nesneler

`screen_events.session_id` kolonu ve `idx_screen_events_session` / `idx_screen_events_screen`
index'leri canlı DB'de var ama **hiçbir .sql dosyasında yok** — tamamen elle eklenmişler.
`activity` ve `sessions/:id` uçları bu kolona bağlı.

### Neden şimdiye kadar fark edilmedi

Geliştirici makinesindeki veritabanı elle tamamlanmış. Java tarafındaki `EntityMappingIT` de
sorunu maskeliyordu: journal'ı atlayıp 13 .sql dosyasını **doğrudan** çalıştırıyor, yani
gerçek migration yolundan daha eksiksiz bir şema kuruyor.

### Önerilen düzeltme (Node repo'su — ONAY BEKLİYOR)

1. Eksik 8 migration için journal kayıtlarını ekle **veya** hepsini kapsayan idempotent tek
   bir baseline migration yaz.
2. Dosyası hiç olmayan nesneler için:

```sql
-- 0013_screen_events_session_id.sql
ALTER TABLE screen_events ADD COLUMN IF NOT EXISTS session_id text;
CREATE INDEX IF NOT EXISTS idx_screen_events_session ON screen_events (session_id, "time" DESC);
CREATE INDEX IF NOT EXISTS idx_screen_events_screen  ON screen_events (app_id, screen_name, "time" DESC);
```

3. Doğrulama: boş bir veritabanında `db:migrate` çalıştırıp şemayı canlı DB ile karşılaştır.

Mevcut ortamlarda hiçbir şey değişmez (nesneler zaten var). Node backend'ine dokunmama kararı
gereği **uygulanmadı**.

---

## ✅ Dayanıklılık boşlukları — KAPATILDI

Endpoint paritesinin yakalayamadığı, yalnız uzun süre çalışınca ortaya çıkan dört boşluk
tamamlandı ve canlıda doğrulandı:

| # | İş | Doğrulama |
|---|-----|-----------|
| 1 | **WS heartbeat** — 30 sn'de bir ping, yanıtsız bağlantıyı kapat | ws istemcisi 30 sn arayla 3 ping aldı, bağlantı açık kaldı |
| 2 | **Zombie consumer temizliği** — açılışta pending devral + eski tüketiciyi sil | Sahte tüketici oluşturuldu, yeniden başlatmada silindi |
| 3 | **Açılışta `funnel_visit_fired` temizliği** — tek adımlı screen_visit funnel'ları için | Kod yolu derlendi; temizlenecek anahtar yoktu |
| 4 | **Süresi dolmuş funnel'ları pasifleştirme** | İzole app ile: gölge modda pasifleştirmedi (doğru), canlı modda pasifleştirdi |

Heartbeat neden önemli: ölü bağlantılar bağlantı haritasında birikince `connectedDeviceIds`
onları da sayıyor ve `data-push` / elle gönderim uçlarının döndüğü `sent` değeri şişiyordu.

Zombie temizliği neden önemli: Redis tüketici kaydını süreç ölünce silmiyor; ölü tüketicide
kalan pending mesajlar kimseye teslim edilmiyor.

> Yol üstünde: Spring Data Redis'te sayı parametresiz `pending(key, consumer)` çağrısı
> "Count must not be negative" ile patlıyor — sınır açıkça verilmeli.

---

## 🔴 Node worker'ları sessizce duruyor — ÜÇÜNCÜ KEZ görüldü

**Belirti yok.** API sağlıklı yanıt veriyor, gclBridge log yazıyor, süreç ayakta — ama Redis
Streams tüketicileri okumayı bırakmış oluyor.

| Olay | Süre | Nasıl fark edildi |
|------|------|-------------------|
| 1. (Faz 2) | ~12 saat | `event-processors` grubunda 167 mesaj birikmişti |
| 2. (Faz 6) | **~2,9 gün** | `shadow-monitor.sh` ilk gerçek koşusunda yakaladı |
| 3. (Test) | **~3,4 gün** | Mobil olay akarken TimescaleDB'ye hiçbir şey yazılmadığı fark edildi |

İkinci olayda kesin kanıt — tüketicilerin boşta kalma süresi:

```
event-processors        (Node)  idle 247.424.839 ms  ≈ 2,9 gün
funnel-matchers         (Node)  idle 247.423.786 ms  ≈ 2,9 gün
event-processors-shadow (Java)  idle 1.009 ms
```

Java aynı stream'i sorunsuz tüketiyordu; yani Redis, ağ ya da veri tarafında sorun yok.
Log'da hiçbir hata yok (`Event processor loop error` sayısı 0), worker'lar açılışta düzgün
başlamış (`Event processor started` + 5 appId).

### Üçüncü olay — 2026-09-15, canlı mobil trafikle

En net kanıt bu oldu: iOS SDK bağlıydı ve **olaylar o anda akıyordu**, ama Node hiçbirini
işlemiyordu.

```
event-processors        (Node)  idle 297.236.990 ms  ≈ 3,4 gün   lag=54  pending=8
funnel-matchers         (Node)  idle 297.236.467 ms  ≈ 3,4 gün   lag=54
event-processors-shadow (Java)  idle       1.580 ms             lag=0
event-processors-dev    (Java)  idle       1.629 ms             lag=0
```

Aynı anda:
* Redis akışına son mesaj **o dakika** düşmüştü (10:57:13)
* Java worker her olayı işliyordu (`dry-run: .../ProductsViewController (dwell)`)
* `screen_events` tablosundaki en son kayıt **4,4 gün öncesine** aitti
* Node API `/api/version` 200 dönüyordu, süreç ayaktaydı, log'da hata yoktu

Yani belirti yalnız consumer group gecikmesinde görünüyor — API, süreç ve log tamamen
sağlıklı görünmeye devam ediyor. Java aynı Redis'i, aynı ağı, aynı veriyi sorunsuz
tükettiği için altyapı kaynaklı olmadığı üçüncü kez doğrulanmış oldu.

**Etkisi:** o süre boyunca ekran eventleri TimescaleDB'ye yazılmaz, funnel'lar eşleşmez,
insight'lar tetiklenmez. Portal ve API normal görünmeye devam eder.

**Geçici çözüm:** platform yeniden başlatma tüketicileri canlandırıyor (iki olayda da işe yaradı).

**Kalıcı çözüm için gerekenler:**
1. Consumer group `lag` ve tüketici `idle` süresine alarm (`shadow-monitor.sh` bunları basıyor)
2. Kök neden araştırması — `XREADGROUP BLOCK` döngüsünün neden sessizce durduğu. Şüpheliler:
   ioredis bağlantısının sessizce kopması (hata fırlatmadan), `while(true)` döngüsünün
   yakalanmamış bir promise reddi ile sonlanması.

> Bu bulgu Java dönüşümünden bağımsız — **bugün canlıda olan** bir sorun. Java tarafı yalnızca
> karşılaştırma imkânı verdiği için görünür oldu.

---

## Teknik borç / riskler

| # | Konu | Risk | Karar |
|---|------|------|-------|
| 1 | Migration kopyası test resource'larında | Node'da yeni migration eklenip `scripts/sync-migrations.sh` çalıştırılmazsa entity testi ESKİ şemaya karşı geçer, kayma fark edilmez | Kabul edildi. Alternatifi Java testinin Node repo'suna dosya yolu bağımlılığıydı; Jenkins'te kırılırdı. |
| 2 | `created_at` / `updated_at` kaynağı | Node'da DB `now()`, Java'da uygulama saati. Ayrı host'ta saat sapması olursa değerler ayrışır | Cutover öncesi doğrulanmalı. Gerekirse `insertable=false` + DB default'a bırakılır. |
| 3 | Doğrulama hatası `details` alanı | Zod ile Bean Validation farklı şekil üretiyor | Kabul edildi. `code`/`message` aynı; portal `details`'i göstermiyor. Contract test'te karşılaştırma dışı. |
| 4 | Liste sıralaması | İki tarafta da `ORDER BY` yok; sıra Postgres'in fiziksel sırası | Parite korunuyor ama ikisi de deterministik değil. Cutover sonrası düzeltilebilir. |
| 5 | `integrations.credentials` | GCP servis hesabı anahtarı tutuyor | REST yanıtında ASLA dönülmemeli. Faz 1'de integrations uçları yazılırken DTO'ya kopyalanmadığı test edilmeli. |

---

## ✅ Çok adımlı funnel hatası — DÜZELTİLDİ (iki sistemde birlikte)

**Neydi:** `evaluateSdkFunnel`'da tamamlanma koşulu `if (state.currentStep > funnel.steps.length)`
idi. `currentStep` "tamamlanan adım sayısı" olduğu için N adımlı funnel'da son adım eşleştiğinde
`currentStep === N` oluyor ve koşul tutmuyordu. Bir üstteki `if (!nextStep)` dalı aynı durumu
daha önce yakalayıp "crash recovery" olarak tamamladığı için dal **ölü koddu**.

**Sonuçları:**
1. Funnel son adımda değil, SONRAKİ herhangi bir eventte tetikleniyordu. Kullanıcı son adımdan
   sonra uygulamayı kapatırsa insight **hiç gitmiyordu**.
2. Crash-recovery dalı `funnel_visit_fired` yazmadığı için `session_once` çok adımlı
   funnel'larda **işlemiyordu** — aynı oturumda tekrar tetiklenebiliyordu.

**Düzeltme:** koşul `>=` yapıldı (Node + Java). `!nextStep` dalı artık yalnızca gerçekten bozuk
durumlar için kalıyor (ör. funnel adımları sonradan kısaltılmışsa).

**Doğrulama (canlı Node, 2 adımlı session_once funnel):**
* Son adım eventinde `Funnel completed` — üçüncü event gerekmedi
* Log "crash recovery" DEĞİL "Funnel completed" diyor → ölü dal artık çalışıyor
* `funnel_visit_fired:{funnelId}:{deviceId}:{sessionId}` yazıldı → dedup işliyor
* `funnel_state` temizlendi, askıda durum kalmadı
* Cihaz bağlı olmadığı için `pending_insight` kuyruğa alındı (beklenen davranış)

Java tarafında `SdkFunnelMatcherTest` düzeltilmiş davranışı kilitliyor (12 test).

**Etki notu:** bu hata bulunduğunda mevcut 10 funnel'ın tamamı tek adımlıydı; tek adımlı
funnel'lar farklı koddan geçtiği için etkilenmiyorlardı. Yani hata canlıda görünür bir soruna
yol açmamıştı — ilk çok adımlı funnel kurulduğunda ortaya çıkacaktı.

---

## Cutover sonrası düzeltilecek — İKİ sistemde birlikte

| # | Konu | Detay |
|---|------|-------|
| 1 | **Ekran grubu `lastSeenAt` yanlış** | `screens.ts`: `members.map(m => m.lastSeenAt).sort().at(-1)` — JS'te karşılaştırıcısız `sort()` `Date`'leri string'e çevirir, sıralama haftanın gün adına göre alfabetik olur ("Fri" < "Mon" < "Sat" < "Sun" < "Thu"). En yeni tarih değil, gün adı alfabetik son olan seçilir. **Portal yanlış tarih gösteriyor.** Java tarafında bilerek birebir kopyalandı (parite), `ScreenServiceGroupingTest` kilitliyor. Düzeltme: `Math.max` / `Comparator.naturalOrder()` — aynı anda iki tarafta, sonra test güncellenir. |

**Neden şimdi değil:** gölge trafik karşılaştırmasında Java'yı "düzeltmek" sürekli fark üretir
ve gerçek regresyonları gizler. Parite kanıtlandıktan sonra iki sistemde birlikte düzeltilir.

---

## Yol haritası dokümanında düzeltilmesi gerekenler

`PathIO_Java_Donusum_Yol_Haritasi.docx` incelemesinde çıkanlar:

| # | Bölüm | Düzeltme |
|---|-------|----------|
| 1 | §2.2 başlığı | "54 endpoint" yazıyor, tablo toplamı ve gerçek sayım **51**. |
| 2 | §2 envanter | "12 PostgreSQL tablosu" — gerçek sayı **13** (`gcl_query_hits` sayılmamış). |
| 3 | §6.1 sözleşme listesi | SDK→backend'de `member_register`, backend→SDK'da `init_error` / `config_update` / `pending_insights` eksik. |
| 4 | §6.1 | Portal WS sözleşmesi (`live_event`, `devices`, `subscribed`, `filter`…) hiç sayılmamış — korunacak sözleşme üç değil **dört**. |
| 5 | Kapsam satırı | "iOS SDK v1.2.13" — güncel sürüm **v1.5.0**; korunacak yüzey büyüdü (`url` / `return_to` / `set_value` aksiyonları, member registry). |
