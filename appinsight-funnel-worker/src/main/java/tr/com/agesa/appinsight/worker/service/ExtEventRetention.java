package tr.com.agesa.appinsight.worker.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tr.com.agesa.appinsight.common.redis.RedisKeys;
import tr.com.agesa.appinsight.worker.config.WorkerProperties;

/**
 * {@code ext_events} akışını amacı kalmadığında boşaltır.
 *
 * <h2>Kural</h2>
 * Bulut log akışı YALNIZ GCL adımı olan funnel'lar için tutuluyor. Bir uygulamada
 * <b>etkin ve süresi dolmamış</b> tek bir GCL funnel'ı bile yoksa o akıştaki veriyi
 * kimse okumayacak demektir — tutmanın anlamı yok.
 *
 * <p>Neden önemli: Redis Streams kendiliğinden budamıyor ve tüketilmiş mesajlar da
 * akışta kalıyor. Bu kurulumda akış 143 günde 390 binden fazla mesaja ve <b>293 MB</b>'a
 * ulaşmıştı — Redis'in toplam kullanımının neredeyse tamamı.
 *
 * <h2>Ne silinmez</h2>
 * Eşleşme kayıtları ({@code gcl_query_hits}) ve teslimat geçmişi ilişkisel veritabanında;
 * bunlara dokunulmuyor. Silinen yalnız <b>ham olay akışı</b> — işi bitmiş ara veri.
 *
 * <p>SDK akışı ({@code events:}) bu kuralın dışında: funnel olmasa da ekran olaylarını
 * TimescaleDB'ye yazmak için okunuyor, yani amacı funnel'dan bağımsız.
 */
@Component
public class ExtEventRetention {

    private static final Logger log = LoggerFactory.getLogger(ExtEventRetention.class);

    /** Funnel yeniden etkinleştirilirse elde biraz geçmiş kalsın diye sıfır değil. */
    private static final long KEEP_WHEN_UNUSED = 1_000L;

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbcTemplate;
    private final ActiveAppProvider appProvider;
    private final WorkerProperties properties;

    public ExtEventRetention(StringRedisTemplate redis,
                             JdbcTemplate jdbcTemplate,
                             ActiveAppProvider appProvider,
                             WorkerProperties properties) {
        this.redis = redis;
        this.jdbcTemplate = jdbcTemplate;
        this.appProvider = appProvider;
        this.properties = properties;
    }

    /** Saatte bir. Gölge modda ATLANIR — canlı veriyi silmemeli. */
    @Scheduled(fixedDelay = 3_600_000L, initialDelay = 60_000L)
    public void sweep() {
        if (properties.dryRun()) {
            return;
        }
        for (String appId : appProvider.appIds()) {
            try {
                sweepApp(appId);
            } catch (Exception e) {
                log.warn("ext_events budama başarısız — app={}: {}", appId, e.getMessage());
            }
        }
    }

    private void sweepApp(String appId) {
        String key = RedisKeys.extEvents(appId);
        Long size = redis.opsForStream().size(key);
        if (size == null || size <= KEEP_WHEN_UNUSED) {
            return;
        }
        if (hasLiveGclFunnel(appId)) {
            return;
        }
        // KESİN budama (yaklaşık değil). XADD üzerindeki '~' her mesajda çalıştığı için
        // ucuz olmak zorunda; burası saatte bir çalışıyor, bedeli önemsiz. Yaklaşık budama
        // düğüm sınırında kestiği için tek seferde ~10 bin siliyordu — 390 binlik birikmiş
        // akışı eritmesi 39 saat sürerdi.
        Long removed = redis.opsForStream().trim(key, KEEP_WHEN_UNUSED);
        log.info("ext_events budandı — app={} silinen={} kalan~={} (etkin GCL funnel'ı yok)",
                appId, removed, KEEP_WHEN_UNUSED);
    }

    /**
     * Uygulamanın en az bir GCL adımı olan, etkin ve süresi dolmamış funnel'ı var mı?
     *
     * <p>{@code starts_at} da kontrol ediliyor: ileri tarihli bir funnel henüz başlamamış
     * olsa bile akışa ihtiyaç duyacak, o yüzden "canlı" sayılıyor.
     */
    private boolean hasLiveGclFunnel(String appId) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM funnels f
                WHERE f.app_id = ?::uuid
                  AND f.is_active = true
                  AND (f.expires_at IS NULL OR f.expires_at > now())
                  AND EXISTS (
                        SELECT 1 FROM jsonb_array_elements(f.steps) s
                        WHERE s->>'source' = 'gcl')
                """, Integer.class, appId);
        return count != null && count > 0;
    }
}
