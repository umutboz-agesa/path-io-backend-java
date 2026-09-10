# Path.IO Backend — Java / Spring Boot

AppInsight platformunun Node.js/TypeScript backend'inin kurumsal Java standardına
taşınmış hâli. Hedef: **davranışsal olarak birebir aynı** sistem.

Yol haritası: `PathIO_Java_Donusum_Yol_Haritasi.docx` (ana repo kökü).

---

## Durum

| Faz | Kapsam | Durum |
|-----|--------|-------|
| 0 | Gradle iskelet, common lib, admin dikey dilimi (apps CRUD), Dockerfile + Jenkinsfile | 🟢 Kod + altyapı tamam, deploy hattı bekliyor |
| 1 | admin mini-service — 51 endpoint | 🟢 **51/51** |
| 2 | funnel-worker — eventProcessor (Redis Streams → TimescaleDB) | 🟢 Tamam — canlı event ile parite doğrulandı |
| 3 | funnel-worker — funnelMatcher (550 satır durum makinesi) | 🟢 Tamam — gölge diff koşusu ile doğrulandı |
| 4 | realtime mini-service — WS ağ geçidi + insightEngine | 🟢 Tamam — WS, insightEngine, 3 uç, live_event |
| 5 | gcl-bridge — Pub/Sub → Redis | 🟢 Tamam — abonelik canlıda doğrulandı |
| 6 | Parity & cutover | 🟡 Parite scripti + cutover runbook hazır; kademeli devir bekliyor |

### Faz 0 — madde madde

Yol haritasındaki Faz 0 tanımına göre:

| Madde | Durum |
|-------|-------|
| Gradle multi-module + Spring Boot 3.5.6 + common lib | ✅ |
| İlk mini-service iskeleti (client/service ayrımı) | ✅ |
| Dikey dilim: apps CRUD, Java'da canlı ve parite doğrulanmış | ✅ |
| **13 tablonun JPA entity + jsonb mapping'i** | ✅ **13/13**, gerçek şemaya karşı test edildi |
| PostgreSQL bağlantısı | ✅ |
| Redis bağlantısı | ✅ yaz/oku testiyle doğrulandı |
| TimescaleDB ayrı pool | ✅ ayrı Hikari havuzu — başlangıç log'unda **iki havuzun da** açıldığı doğrulandı (bkz. aşağıdaki not) |
| Dockerfile | ✅ image build edildi, container ayağa kalktı, **yanıtı Node ile bayt bayt aynı** |
| Jenkinsfile | ⚠️ yazıldı, **çalıştırılmadı** — Jenkins erişimi gerekiyor |
| External config (Bitbucket) | 🟡 profil yapısı var, external config bağlanmadı |
| OpenShift'e deploy | ❌ erişim gerekiyor |

Kalan üç madde de **altyapı erişimi** istiyor (Jenkins, Bitbucket external config, OpenShift) —
kod tarafında Faz 0'da yapılacak bir şey kalmadı.

> **Düzeltildi (Faz 2'de fark edildi):** Faz 0'da "ayrı Timescale havuzu kuruldu" denmişti ama
> aslında **tek havuz** vardı. Spring Boot'un `DataSourceAutoConfiguration`'ı
> `@ConditionalOnMissingBean(DataSource.class)` ile çalışıyor; ikinci bir `DataSource` bean'i
> tanımlandığı anda ana veri kaynağını hiç oluşturmuyor ve JPA sessizce Timescale havuzuna
> bağlanıyor. Başlangıç log'unda yalnız `appinsight-timescale-pool` açıldığı görülünce
> yakalandı. `DataSourceConfig` ile ana havuz artık açıkça `@Primary` olarak tanımlanıyor;
> iki servis de iki havuzla başlıyor. Ders: "iki havuz var" iddiası ancak log'da iki
> `Starting...` satırı görülerek doğrulanır.

### Entity eşleme doğrulaması

13 entity'nin tamamı **gerçek Drizzle şemasına** karşı test ediliyor — Hibernate'in kendi
ürettiği şemaya değil. İki varyant aynı testleri koşturur:

| Test | Şema kaynağı | Ne zaman koşar |
|------|--------------|----------------|
| `EntityMappingIT` | Testcontainers + gerçek migration'lar (sıfırdan) | Docker varsa (CI) |
| `LocalDbEntityMappingTest` | Geliştiricinin canlı veritabanı | Postgres 5432'de açıksa |

İkisi de yoksa testler **atlanır**, kırmızı yanmaz. Testler transaction içinde koşar ve geri
alınır — canlı veriye kalıcı satır yazılmaz.

Migration'lar `src/test/resources/db/migrations` altında kopya tutulur;
`scripts/sync-migrations.sh` ile tazelenir. **Node tarafında yeni migration eklenip bu script
çalıştırılmazsa test eski şemaya karşı geçmeye devam eder** — bilinçli kabul edilmiş risk.

### Eşlemede yakalanan üç tuzak

| Tablo | Tuzak |
|-------|-------|
| `payload_templates` | Kolon adı `schema` — PostgreSQL rezerve kelimesi, tırnaklanması şart (`@Column(name = "\"schema\"")`). |
| `insights` | `target_screens` **jsonb dizi**, `text[]` değil. `apps.platforms` ile aynı sanılırsa okuma anında patlar. |
| `sessions` | Birincil anahtar `text`, `uuid` değil — değeri SDK üretir, olduğu gibi saklanır. |

---

## Teknoloji

- Java 21 (Gradle toolchain otomatik indirir — makinede kurulu olması gerekmez)
- Spring Boot 3.5.6, Spring Cloud 2025.0.0 (OpenFeign)
- Gradle 8.14 (wrapper repoda)
- PostgreSQL / TimescaleDB (JDBC + HikariCP), Redis (Lettuce)

## Modül yapısı

```
path-io-backend-java/
├── appinsight-common/                    ortak: hata tipleri, Redis anahtarları, JSON parite
├── appinsight-admin/
│   ├── appinsight-admin-client/          Feign arayüzü + DTO'lar (başka servisler dependency alır)
│   └── appinsight-admin-service/         controller → service → repository + Dockerfile + Jenkinsfile
├── appinsight-funnel-worker/             Redis Streams tüketicisi + ingest + filtre motoru
├── appinsight-realtime/                  WS ağ geçidi (SDK + portal) + bağlantı haritası
├── appinsight-realtime-client/           realtime'ın Feign arayüzü (worker ve admin kullanır)
└── appinsight-gcl-bridge/                Google Pub/Sub → Redis ext_events köprüsü
```

### Worker gölge (shadow) modu

Worker **varsayılan olarak gölge modda** başlar: ayrı consumer group + `dry-run: true`.

| | Node (canlı) | Java (gölge) |
|---|---|---|
| Consumer group | `event-processors` | `event-processors-shadow` |
| Tüketici adı | `worker-main` | `worker-shadow` |
| Yazma | TimescaleDB + screens + devices | **yok** (dry-run) |

Redis Streams'te her consumer group mesajların **tümünü** alır; ayrı grup kullanmak Java'nın
Node'un mesajlarını çalmasını engeller. Aynı isim kullanılsaydı her mesaj yalnız birine giderdi
ve canlı sistem bozulurdu. Cutover'da `consumer-group: event-processors`,
`consumer-name: worker-main` ve `dry-run: false` yapılır.

```bash
./gradlew :appinsight-funnel-worker:bootRun --args='--spring.profiles.active=local'   # :8090
```

**Portal `live_event`:** worker Redis Pub/Sub kanalına (`live_events`) yayınlar, realtime
dinleyip portal WS oturumlarına iletir. Node'da bu aktarım yoktu — eventService aynı process
içinde portale yazıyordu. Pub/Sub seçildi çünkü ekran eventi yüksek hacimli; her olay için
HTTP çağrısı gereksiz yük olurdu. Gölge modda yayın yapılmaz (portal çift kayıt görürdü).

### gcl-bridge — paralel çalıştırma uyarısı

Redis consumer group'larından **farklı** bir durum: Pub/Sub'da aynı subscription'a bağlanan
tüketiciler mesajları **paylaşır**, "ayrı grup" seçeneği yoktur. Node'un köprüsü ve Java
köprüsü aynı anda çalışırsa her mesaj yalnız birine gider — gölge karşılaştırma yapılamaz,
üstelik Node'un akışı yarıya iner.

Bu yüzden paralel dönemde ya Node'un köprüsü kapatılmalı ya da Java için **ayrı bir
subscription** açılmalıdır. Yerel doğrulamada Java köprüsü çalıştırılıp abonelik kurulduğu
görüldükten sonra kapatıldı.

### Faz 4 uçtan uca zincir doğrulaması

Node kapalıyken, yalnız Java servisleriyle tam akış koşuldu:

```
SDK (ws istemcisi) → realtime :3011 → Redis stream → worker :8090
   → funnel eşleşti → Feign dispatch → realtime insightEngine → insight_push → SDK
```

| Ölçüm | Sonuç |
|---|---|
| Cihaz `insight_push` aldı mı | ✓ title/body/display/force doğru |
| `insight_deliveries` | ✓ `delivered`, doğru `funnel_id` |
| `trigger_ctx` | ✓ `funnel_completed`, `stepsCompleted=2` |
| `insight_sent` frekans sayacı | ✓ 1 |
| `funnel_state` | ✓ temizlendi |
| `funnel_visit_fired` | ✓ yazıldı |

Test verisi temizlendi.

**Dispatch kararı (§3.4):** worker → realtime çağrısı **Feign + tek replika**. Yol haritası
bilinçli olarak önce bunu öneriyor; doğrulanmamış bir motoru doğrulanmamış bir dağıtım
katmanıyla birlikte test etmemek için. Parite kanıtlandıktan sonra Redis Pub/Sub fan-out'a
geçilecek — o zamana kadar realtime replika sayısı **1 olmalı**.

**Gölge modda dispatch YAPILMAZ:** Node aynı eventi işleyip kendi push'unu gönderdiği için
Java da gönderirse cihaz insight'ı iki kez görür. `dry-run: true` iken dispatch atlanıyor.

### Faz 3 gölge diff koşusu

3 adımlı bir `session_once` funnel'a, araya alakasız bir ekran serpiştirilmiş 4 eventlik akış
gönderildi. Node gerçek anahtarlara, Java `shadow:` ön ekli anahtarlara yazdı:

| | Node (gerçek) | Java (gölge) |
|---|---|---|
| `funnel_state` (akış sonunda) | yok ✓ | yok ✓ |
| `funnel_visit_fired:…:{device}:{session}` | var ✓ | var ✓ |
| Karar dizisi | started → advanced → completed | **aynı** |

Alakasız event ikisinde de akışı ilerletmedi. Java'nın karar dizisi `funnel.decision` logger'ına
tek satırlık karşılaştırılabilir biçimde yazılıyor.

### Faz 2 parite doğrulaması (canlı event)

Redis stream'ine sentetik bir ekran eventi yazıldı; Node ve Java aynı mesajı **ayrı consumer
group'lardan** okuyup işledi:

| Ölçüm | Sonuç |
|---|---|
| `screen_events` satır sayısı | 2 (her işlemciden bir tane) |
| Satırların farklı içerik sayısı | **1** → dokuz kolonun tamamı özdeş |
| `screens.event_count` | 2 → upsert mantığı da aynı |
| Node'un consumer group'u | bozulmadı, mesajı ayrıca aldı (lag 0) |

Test verisi sonrasında temizlendi.

**Yan bulgu:** doğrulama sırasında Node'un event processor'ının ~12 saattir tüketmediği
görüldü (`event-processors` grubunda 167 mesaj birikmişti, log 7 saattir yazılmıyordu).
Platform yeniden başlatılınca backlog işlendi. Uzun süre ayakta kalan ts-node-dev sürecinin
worker döngüsü sessizce ölebiliyor — canlıda izlenmesi gereken bir davranış.

Her mini-service `client` + `service` alt projesinden oluşur. `client` yalnızca
arayüz ve DTO içerir; iş mantığı ve repository barındırmaz.

---

## Servisleri ayağa kaldırma

```bash
./scripts/java-start.sh                       # local ortam, gölge mod
./scripts/java-start.sh --env dev             # dev ortamı
./scripts/java-start.sh --mode live           # canlı mod (Node worker'ı kapalıyken)
./scripts/java-start.sh --only admin,worker   # yalnız seçilen servisler
./scripts/java-start.sh --with-gcl            # gcl-bridge de başlar
./scripts/java-start.sh --no-portal           # web portalı başlatma

./scripts/java-stop.sh                        # YALNIZ Java'yı durdurur
./scripts/java-stop.sh --env dev --only worker
./scripts/durum.sh                            # hangi ortam ayakta, kim yazıyor
```

### Web portal

`java-start.sh` portalı da ayağa kaldırır (`local.env` içinde `START_PORTAL=true`),
`java-stop.sh` da kapatır. Tek komutla tam ortam:

```bash
./scripts/java-start.sh     # Java servisleri + portal
```

Portal **React** ve dönüşüm kapsamı dışında; buradan başlatılmasının tek nedeni tek
komutla tam ortamın kalkması. dev/test/prod'da portal ayrı deploy edilir — o ortam
dosyalarında `START_PORTAL=false`.

Portalın hangi backend'e konuştuğu bu scriptten değil, `web/.env` içindeki
`VITE_API_URL`'den belirlenir. `durum.sh` portal satırının altında hedefi gösterir:

```
Portal   :5173  ✓ açık  (node)
  └ API http://localhost:3000 → Node   WS ws://localhost:3001
```

### Ortam yapılandırması

Her ortam `scripts/env/<ad>.env` dosyasıyla tanımlanır. **`application.yml` ortamdan
ortama değişmez** — bağlantı bilgileri ortam değişkeni olarak geçer, varsayılanları
yerel docker-compose değerleridir.

| Dosya | Durum |
|---|---|
| `scripts/env/local.env` | git'te — kimlik bilgisi içermez |
| `scripts/env/{dev,test,prod}.env.example` | git'te — şablon |
| `scripts/env/{dev,test,prod}.env` | **git'te DEĞİL** — parola içerir (`.gitignore`) |

```bash
cp scripts/env/dev.env.example scripts/env/dev.env   # doldur, sonra:
./scripts/java-start.sh --env dev
```

Değişkenler: `DB_HOST/PORT/NAME/USER/PASSWORD`, `REDIS_HOST/PORT/PASSWORD`,
`TSDB_*` (verilmezse `DB_*` kullanılır), `ADMIN_PORT`/`REALTIME_PORT`/`WORKER_PORT`/`GCL_PORT`,
`APPINSIGHT_ADMIN_URL`, `REALTIME_URL`, `WORKER_MODE`, `REQUIRE_DOCKER`.

OpenShift/Kubernetes'te aynı değişkenler ConfigMap + Secret'tan verilir; script yerine
Deployment `env:` bloğu kullanılır. Dosya değişikliği gerekmez.

### Aynı Redis'i paylaşan ikinci örnek

Yerelde `local` ve `dev` örneklerini yan yana çalıştırmak mümkün, ama iki ayar zorunlu:

| Ayar | Neden |
|---|---|
| Farklı portlar | `ADMIN_PORT`/`REALTIME_PORT`/`WORKER_PORT` çakışmasın |
| **Farklı consumer group + tüketici adı** | Aynı kalırsa Redis ikisini **tek tüketici** sayar ve mesajları BÖLÜŞÜRLER — her örnek olayların yalnız bir kısmını görür |

```bash
APPINSIGHT_WORKER_CONSUMER_GROUP=event-processors-dev
APPINSIGHT_WORKER_CONSUMER_NAME=worker-dev
```

Ayrı Redis kullanan gerçek ortamlarda (dev/test/prod sunucuları) bu gerekmez.

`durum.sh` grupları Redis'ten dinamik keşfeder, sabit listeden değil — ortam başına
açılan gruplar da görünür.

### app-id keşfi

Worker dinleyeceği app listesini `appinsight.worker.app-ids`'ten alır. **Boşsa DB'den
keşfeder** (`SELECT id FROM apps WHERE is_active = true`) — Node de böyle yapıyor
(`index.ts` → `appService.listActive()`), yani bu davranış paritenin parçası.

Taşınabilirlik için şart: her ortama elle UUID listesi yazmak gerekmiyor. Liste açılışta
bir kez çözülür; yeni app eklendiğinde worker yeniden başlatılmalı (Node'da da öyle).

### Başlatma güvenlikleri

* **Canlı mod kilidi** — `--mode live`, Node `:3000` ayaktaysa başlamayı REDDEDER.
  İkisi birden yazarsa ekran olayları ve funnel durumu çiftlenir.
* **TCP ön kontrolü** — DB/Redis erişilemiyorsa 30 sn bekleyip patlamak yerine hemen söyler.
* **Nazik kapatma** — `java-stop.sh` önce SIGTERM gönderir ki `@PreDestroy` tüketici
  döngüsünü düzgün durdursun; SIGKILL ile ölürse pending mesajlar tüketicide asılı kalır.
* **Docker'a dokunmaz** — Node'un `stop.sh`'ı Postgres+Redis'i de durdurur, bu script durdurmaz.

### Node'un `stop.sh`'ı ile ilgili tuzak

Node'un `stop.sh`'ı port listesinde **:8080**'i de öldürüyordu — orası artık Java admin'in
portu. Yani `bash start.sh` demek Java admin'i sessizce öldürmek demekti. `stop.sh` düzeltildi:
8080'i bir Java süreci tutuyorsa atlıyor.

`stop.sh` yine de Postgres+Redis'i durdurur. Java bunu atlatıyor (Lettuce yeniden bağlanıyor,
Hikari bayat bağlantıları atıyor — kesinti testinde 0 ERROR), ama kesinti boyunca olay işlenmez.

### Hangi ortamın ayakta olduğu nasıl anlaşılır

REST yanıtları **bayt bayt aynı** — parite hedefi bu, dolayısıyla gövdeye bakarak ayırt
edilemez. Güvenilir işaretler:

| İşaret | Node | Java |
|---|---|---|
| Portu tutan süreç | `node` | `java` |
| `/actuator/health` | 404 | `{"status":"UP"}` |
| Helmet başlıkları (`X-Frame-Options`, CSP, HSTS) | var | yok |
| `Content-Type` | `application/json; charset=utf-8` | `application/json` |
| HTTP durum satırı | `200 OK` | `200` (Spring reason-phrase yazmaz) |
| Consumer group | `event-processors` + `funnel-matchers` | `event-processors-shadow` (gölge) |

`durum.sh` bunların hepsini tek ekranda basıyor.

> `Content-Type`'taki charset farkı kozmetik: gövde baytları birebir aynı UTF-8
> (Türkçe karakterlerle doğrulandı). Parite scripti gövde + status karşılaştırıyor, başlıkları değil.

---

## Parite doğrulama

```bash
./scripts/parity/compare-endpoints.sh <appId>          # varsayılan :3000 ↔ :8080
./scripts/parity/compare-endpoints.sh <appId> <node> <java>
```

İki sunucuya aynı isteği atar, yanıtları **bayt bayt** karşılaştırır; fark varsa JSON'ları
biçimlendirip diff'ler. 22 kontrol: apps CRUD, ekranlar, şablonlar, deeplink, cihazlar,
oturumlar, aktivite, funnel, insight, entegrasyon, gcl, member ve hata yolları.

> İki sunucu **aynı veritabanına** bağlı olmalı; farklı DB'ye bakarlarsa karşılaştırma
> anlamsızdır.

Sürekli izleme:

```bash
./scripts/parity/shadow-monitor.sh              # tek seferlik
./scripts/parity/shadow-monitor.sh --watch 60   # 60 sn'de bir
./scripts/parity/shadow-monitor.sh --watch 60 --rest
```

Dört şeyi karşılaştırır: consumer group gecikmesi, `funnel_state` (asıl karar sinyali),
`funnel_visit_fired` dedup anahtarları ve teslimat sayısı. Gölge taraf `shadow:` ön ekli
anahtarlar kullandığı için ön ek kırpılıp iki taraf doğrudan diff'lenir. Fark bulursa
çıkış kodu 1.

> İlk gerçek koşusunda Node'un worker'larının ~2,9 gündür sessizce durduğunu yakaladı
> (bkz. `docs/BACKLOG.md`).

Geçiş planı: **`docs/CUTOVER.md`** — bileşen bazında sıra, her adımın geri alma yolu ve
izlenecek metrikler.

## Çalıştırma

Mevcut Node platformunun veritabanını kullanır — **ayrı DB kurmaya gerek yok**,
Node'u kapatmaya da gerek yok. İki sistem aynı DB üzerinde paralel çalışır
(yol haritası §6.2, strangler-fig).

```bash
# 1. Node tarafının docker-compose'u ayakta olmalı (Postgres + Redis)
bash ../start.sh          # ya da zaten çalışıyorsa atla

# 2. Java admin servisi (:8080)
./gradlew :appinsight-admin:appinsight-admin-service:bootRun --args='--spring.profiles.active=local'
```

| Servis | Port |
|--------|------|
| Node backend (mevcut) | 3000 |
| Java admin (yeni) | 8080 |

```bash
./gradlew build     # derleme + test
./gradlew test      # yalnız test

# Docker image
docker build -f appinsight-admin/appinsight-admin-service/Dockerfile -t appinsight-admin:local .

# Node tarafında migration eklendiyse test fixture'larını tazele
./scripts/sync-migrations.sh
```

---

## Korunan sözleşmeler

Bu projenin tek başarı ölçütü, aşağıdakilerin **değişmemesi**:

1. **REST kontratı** — `/api/v1/` prefix, aynı path, aynı JSON alan adları, aynı status kodları.
   Web portal (React) değişmeden çalışmalı.
2. **WebSocket protokolü** — SDK ↔ backend mesaj tipleri ve alanları (Faz 4).
3. **Redis anahtar & TTL formatları** — `RedisKeys` sınıfında sabitlenmiştir. Paralel
   çalıştırmanın şartı budur; değiştirilirse dedup kaçar, opt-out yeniden tetiklenir.
4. **Veritabanı şeması** — Drizzle migration'ları ile yönetilir. Hibernate `ddl-auto: none`
   ile çalışır ve şemaya asla dokunmaz.

### Doğrulanmış parite

Canlı Node (`:3000`) ve Java (`:8080`) aynı DB üzerinde karşılaştırıldı.

**apps (6 uç)** — hepsi bayt bayt aynı:

| Uç | Sonuç |
|----|-------|
| `GET /apps` (+ page/limit/search varyantları) | ✅ aynı |
| `GET /apps/{id}` · `sdk-config` · 404 gövdesi | ✅ aynı |
| `POST /apps` → 201, alan kümesi, 64 karakter hex apiKey | ✅ aynı |
| `PATCH /apps/{id}` → 200 · `DELETE` → 204 + sonrasında 404 | ✅ aynı |

**screens (3) · payload-templates (5) · deeplink-pages (4)**:

| Uç | Sonuç |
|----|-------|
| `GET /apps/{id}/screens` — düz liste + kanonik gruplama | ✅ aynı |
| `PATCH /apps/{id}/screens/{sid}` → `{"ok":true}`, 4 doğrulama senaryosu | ✅ aynı |
| `DELETE /apps/{id}/screens/{sid}` → 204, kayıt yoksa da 404 atmaz | ✅ aynı |
| payload-templates CRUD (5 uç) + `App not found` / `Template not found` | ✅ aynı |
| deeplink-pages CRUD (4 uç) + Zod default'ları (`ios`, `[]`, `true`) | ✅ aynı |
| Tanımsız route → Fastify'ın 404 gövdesi (alan sırası dahil) | ✅ aynı |

**devices (5) · gcl-queries (6) · members (1)**:

| Uç | Sonuç |
|----|-------|
| `GET /apps/{id}/activity` — cihaz başına son event (`DISTINCT ON`) | ✅ aynı |
| `GET /apps/{id}/activity?deviceId=&limit=&offset=` | ✅ aynı |
| `GET /apps/{id}/devices` · `sessions` · `devices/{d}/sessions` | ✅ aynı |
| `GET /apps/{id}/sessions/{sid}` — 12 oturum × 2 liste, sıra dahil | ✅ aynı |
| gcl-queries CRUD + hits (6 uç, ham dizi + PUT + farklı 404 gövdesi) | ✅ aynı |
| `GET /apps/{id}/members` (+ `?screen=`) | ✅ aynı |

**integrations (5)**:

| Uç | Sonuç |
|----|-------|
| `GET` liste — ham dizi, credentials maskeli (alan sırası dahil) | ✅ aynı |
| `POST` → 201 · aynı tip ikinci kez → 409 | ✅ aynı |
| `PUT` (kısmi güncelleme, `status`→pending, `lastError`→null) · `DELETE` → 204 | ✅ aynı |
| Doğrulama: 8 senaryo (eksik/hatalı config ve credentials, tip enum) | ✅ aynı |
| `POST /test` — eksik alan dalları, `status`/`lastError` yazımı | ✅ aynı |

**funnels (7/8) · insights (6/8)**:

| Uç | Sonuç |
|----|-------|
| funnels CRUD + toggle + doğrulama (isim, step sayısı, timeout aralığı) | ✅ aynı |
| `GET /funnels/{id}/history` (+ limit/offset/status/userAction/deviceId filtreleri) | ✅ aynı |
| `GET /funnels/{id}/history/devices` — ham SQL, camelCase alias'lar | ✅ aynı |
| insights CRUD + deliveries + `Cannot edit a sent insight` | ✅ aynı |
| Insight doğrulama: status/display.style/action.type/target union — 14 senaryo | ✅ aynı |

**Funnel yanıtlarında iki farklı şekil:** `GET liste` motor temsilini (`FunnelDefinition`),
`POST`/`PATCH` ham Drizzle satırını döner. Alanlar aynı, **sıra farklı** (`triggerMode` ↔
`isActive`). Node'da liste `toDefinition()`'dan, create/update doğrudan satırdan geçtiği için
oluşan bir tutarsızlık; iki ayrı DTO ile korunuyor.

**Kısmi güncellemede "gönderilmedi ≠ null":** funnels ve insights PATCH gövdeleri ham `Map`
olarak alınıyor. Node her alanı `!== undefined` ile kontrol ettiğinden gönderilmeyen alan
korunur, açıkça `null` gönderilen alan temizlenir — record ile bu ikisi ayırt edilemezdi
(`startsAt`/`expiresAt`/`scheduledAt` için kritik).

**Credential maskeleme:** `private_key` → `••••••••`, `private_key_id` → ilk 8 karakter +
`••••••••`. Node bunu destructuring ile yaptığı için maskelenen iki alan **nesnenin sonuna
taşınıyor**; alan sırası JSON'da göründüğü için bu davranış da birebir üretildi.
Ham servis hesabı anahtarı hiçbir uçtan dışarı çıkmıyor.

#### Zaman serisi uçlarında üç tuzak

Bu uçlar Node'da drizzle'ı atlayıp ham `pg` sorgusu kullanıyor; bu üç davranış oradan geliyor:

1. **Zaman damgası ISO değil.** drizzle-orm, `pg` sürücüsünün timestamptz ayrıştırıcısını global
   olarak değiştiriyor; ham sorgu sonucu Postgres'in kendi metni oluyor:
   `2026-04-25 20:29:42.499+00` — `T`/`Z` yok, sondaki sıfırlar kırpılmış. Java'da aynı çıktı
   için render Postgres'e bırakıldı (`::text`) ve **oturum saat dilimi UTC'ye sabitlendi**
   (`connection-init-sql`), yoksa PgJDBC JVM saat dilimini kullanıp `+03` yazardı.
2. **`COUNT`/`SUM` sonuçları string.** `pg` sürücüsü `bigint` değerlerini JavaScript'te string
   döndürür (güvenli tamsayı sınırı). Yani `"views":"3"`, `3` değil.
3. **Alan adları snake_case.** Ham SQL sonucu olduğu gibi JSON'a çevriliyor; `device_id`,
   `screen_name`… Tipli DTO'ya çevirmek portalin okuduğu adları kaydırırdı.

`ORDER BY` da `::text` alias'ına değil, gerçek `timestamptz` kolonuna bakmalı — alias üzerinden
sıralamak aynı saniyedeki satırların sırasını değiştiriyordu.

### Bilinen sapmalar

| Konu | Durum |
|------|-------|
| Doğrulama hatası `details` alanı | Node'da Zod `err.errors`, Java'da Bean Validation ihlalleri. `code` ve `message` aynı (`VALIDATION_ERROR` / `Validation failed`), `details` içeriği farklı. Portal bu alanı göstermiyor; contract test'te karşılaştırma dışı. |
| `created_at` / `updated_at` kaynağı | Node'da kolon DEFAULT `now()` (DB saati), Java'da JPA insert öncesi `Instant.now()` (uygulama saati). Ayrı host'ta saat sapması olursa fark oluşur — cutover öncesi doğrulanmalı. |
| Liste sıralaması (`/apps`) | İki tarafta da `ORDER BY` yok; sıra Postgres'in fiziksel sırasıdır. Parite korunuyor ama ikisi de deterministik değil. |
| `POST /integrations/{id}/test` hata **metni** | Yapı aynı (`{"ok":false,"error":…}`), `status`/`lastError` yazımı aynı; ama metnin kendisi istemci kütüphanesinden geliyor. Node'un `@google-cloud/pubsub`'ı 60 sn yeniden deneyip uzun bir gRPC yığını döndürüyor, Java istemcisi hemen `Invalid PKCS#8 data.` diyor. Aynı cümleyi üretmek mümkün değil. |
| Credential doğrulamada e-posta/URL uç örnekleri | Zod'un `.email()` / `.url()` regex'leri ile Java'daki basit kontroller tuhaf ama teknik olarak geçerli adreslerde ayrışabilir. Gerçek servis hesabı anahtarlarında fark üretmez. |

### Bilerek taşınan hata

`GET /apps/{id}/screens` yanıtındaki grup `lastSeenAt` değeri **yanlış** — ve Java tarafında
da yanlış üretiliyor. Node'daki ifade `members.map(m => m.lastSeenAt).sort().at(-1)`;
JavaScript'te karşılaştırıcısız `sort()` elemanları string'e çevirir, `Date` de
`"Mon Aug 17 2026 …"` biçimine dönüşür. Sonuç: en yeni tarih değil, **haftanın gün adı
alfabetik olarak en sonda olan** seçilir ("Fri" &lt; "Mon" &lt; "Sat" &lt; "Sun" &lt; "Thu").

Düzeltilmedi çünkü bu proje davranışsal parite üzerine kurulu: burada düzeltmek gölge trafik
karşılaştırmasında sürekli fark üretir ve gerçek regresyonları gizler.
`ScreenServiceGroupingTest` bu davranışı kilitliyor; `docs/BACKLOG.md`'de cutover sonrası
İKİ sistemde birlikte düzeltilmek üzere kayıtlı.

**Zaman damgası formatı:** Postgres `timestamptz` mikrosaniye tutar, Node'un `pg`
sürücüsü milisaniyeye kırpar. Java'da `InstantMillisSerializer` aynı kırpmayı yapar ve
kesir hanesini her zaman 3 basamak yazar (`2026-04-22T11:46:28.822Z`). Bu davranış
`InstantMillisSerializerTest` ile korunuyor — kaldırılırsa her tarih alanı sapar.
