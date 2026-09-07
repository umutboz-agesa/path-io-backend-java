package tr.com.agesa.appinsight.worker.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tr.com.agesa.appinsight.worker.config.WorkerProperties;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@code funnelMatcher.ts → clearStaleVisitFiredKeys} karşılığı.
 *
 * <h2>Ne yapıyor</h2>
 * Açılışta, <b>tek adımlı + {@code screen_visit} + SDK kaynaklı</b> aktif funnel'ların
 * {@code funnel_visit_fired} anahtarlarını siler.
 *
 * <h2>Neden</h2>
 * {@code screen_visit} semantiği "kullanıcı ekrana her girdiğinde tetiklenebilsin" demek.
 * Dedup anahtarı bir cooldown süresi taşıyor; servis yeniden başladığında bu anahtarlar
 * Redis'te duruyor ve funnel, cooldown dolana kadar tetiklenmiyor. Yeniden başlatma sonrası
 * temiz sayfa açmak için siliniyor.
 *
 * <p>Dikkat: yalnız bu üç koşulu birden sağlayan funnel'lar temizleniyor. {@code session_once}
 * funnel'larının anahtarları KORUNUR — orada semantik "oturumda bir kez", yeniden başlatma
 * bunu sıfırlamamalı.
 */
@Component
public class StartupVisitKeyCleaner {

    private static final Logger log = LoggerFactory.getLogger(StartupVisitKeyCleaner.class);

    private final ActiveFunnelCache funnelCache;
    private final FunnelStateStore stateStore;
    private final StringRedisTemplate redis;
    private final WorkerProperties properties;

    public StartupVisitKeyCleaner(ActiveFunnelCache funnelCache,
                                  FunnelStateStore stateStore,
                                  StringRedisTemplate redis,
                                  WorkerProperties properties) {
        this.funnelCache = funnelCache;
        this.stateStore = stateStore;
        this.redis = redis;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    @SuppressWarnings("unchecked")
    public void clean() {
        for (String appId : properties.appIds()) {
            try {
                for (Map<String, Object> funnel : funnelCache.activeFunnels(UUID.fromString(appId))) {
                    if (!"screen_visit".equals(funnel.get("triggerMode"))) {
                        continue;
                    }
                    List<Map<String, Object>> steps = (List<Map<String, Object>>) funnel.get("steps");
                    if (steps == null || steps.size() != 1 || !"sdk".equals(steps.get(0).get("source"))) {
                        continue;
                    }

                    String pattern = stateStore.visitKey(String.valueOf(funnel.get("id")), "*", null);
                    Set<String> keys = redis.keys(pattern);
                    if (keys != null && !keys.isEmpty()) {
                        redis.delete(keys);
                        log.info("Açılışta {} funnel_visit_fired anahtarı temizlendi — funnel={}",
                                keys.size(), funnel.get("id"));
                    }
                }
            } catch (Exception e) {
                // Node'da da non-fatal: temizlik yapılamazsa worker yine de çalışmalı
                log.warn("Açılış dedup temizliği başarısız (kritik değil) — app={}: {}", appId, e.getMessage());
            }
        }
    }
}
