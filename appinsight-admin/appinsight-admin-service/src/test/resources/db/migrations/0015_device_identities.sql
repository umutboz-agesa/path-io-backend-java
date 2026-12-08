-- GA4/Firebase kimlik köprüsü.
--
-- GA'daki bir kullanıcıyı AppInsight cihazına bağlar. İki anahtar taşınıyor:
--   analytics_user_id     → GA BigQuery export'taki `user_id`.  Yalnız login SONRASI
--                           event'lere yapışır; giriş yapmamış kullanıcıda boştur.
--   analytics_instance_id → GA export'taki `user_pseudo_id` (Firebase appInstanceID).
--                           İlk açılıştan itibaren var, login gerektirmez.
--
-- Neden ayrı tablo, `devices`'a kolon değil: ilişki N:N. Bir cihazda birden çok
-- kullanıcı login olur (ortak tablet, test cihazı), bir kullanıcının birden çok
-- cihazı olur. Tek kolon bunların hepsini kaybeder, son yazanı tutar.

CREATE TABLE IF NOT EXISTS "device_identities" (
  "id"                    uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
  "app_id"                uuid NOT NULL REFERENCES "apps"("id") ON DELETE CASCADE,
  "device_id"             text NOT NULL,
  "analytics_user_id"     text,
  "analytics_instance_id" text,
  "first_seen"            timestamp with time zone NOT NULL DEFAULT now(),
  "last_seen"             timestamp with time zone NOT NULL DEFAULT now()
);

-- Aynı (cihaz, kullanıcı) çifti tek satır olmalı — SDK her soğuk açılışta kimliği
-- yeniden gönderiyor, upsert bu indekse dayanıyor.
--
-- analytics_user_id NULL olabildiği ve NULL'lar UNIQUE'te eşit sayılmadığı için
-- COALESCE ile sabit bir sentinel'e indiriyoruz; aksi hâlde login'den önce gelen
-- her mesaj yeni bir satır açardı.
CREATE UNIQUE INDEX IF NOT EXISTS "device_identities_uniq"
  ON "device_identities" ("app_id", "device_id", COALESCE("analytics_user_id", ''));

-- GA sorgusu user_id listesi döndürüyor, biz device_id'ye çeviriyoruz: aramanın
-- yönü bu. Partial indeks, çünkü login öncesi satırlarda bu kolon NULL.
CREATE INDEX IF NOT EXISTS "device_identities_user_idx"
  ON "device_identities" ("app_id", "analytics_user_id")
  WHERE "analytics_user_id" IS NOT NULL;

-- Giriş yapmamış kullanıcıların kümesi için aynı arama instance_id üzerinden yapılır.
CREATE INDEX IF NOT EXISTS "device_identities_instance_idx"
  ON "device_identities" ("app_id", "analytics_instance_id")
  WHERE "analytics_instance_id" IS NOT NULL;

-- Activity Log satır başına kimlik gösterecek: (app_id, device_id) ile en son
-- göreni çekiyor.
CREATE INDEX IF NOT EXISTS "device_identities_device_idx"
  ON "device_identities" ("app_id", "device_id", "last_seen" DESC);
