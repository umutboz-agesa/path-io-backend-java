package tr.com.agesa.appinsight.admin.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tr.com.agesa.appinsight.common.redis.RedisKeys;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * {@code funnelService.restart} karşılığı — funnel'ı "hiç çalışmamış" hâline döndürür.
 *
 * <p>Üç grup temizlik yapılır; sırası Node ile aynı:
 * <ol>
 *   <li>{@code funnel_state} ve {@code funnel_visit_fired} — cihazların ilerlemesi ve dedup</li>
 *   <li>Funnel'a bağlı her insight için {@code insight_sent} (frekans), {@code insight_optout}
 *       (kalıcı gizleme) ve {@code pending_insight} (offline kuyruk)</li>
 *   <li>{@code insight_deliveries} — teslimat geçmişi</li>
 * </ol>
 *
 * <p>Dönen insight id listesi çağırana lazım: bağlı cihazlara {@code force_clear_optout}
 * gönderilecek. <b>Yalnız Redis'i temizleyip cihazlara haber vermemek</b> insight'ın cihazda
 * kalıcı gizli kalmasına yol açar — SDK kendi UserDefaults opt-out'unu tutuyor.
 */
@Service
public class FunnelRestartService {

    private static final Logger log = LoggerFactory.getLogger(FunnelRestartService.class);

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redis;

    public FunnelRestartService(JdbcTemplate jdbcTemplate, StringRedisTemplate redis) {
        this.jdbcTemplate = jdbcTemplate;
        this.redis = redis;
    }

    @Transactional
    public List<String> restart(UUID appId, UUID funnelId) {
        deleteByPattern(RedisKeys.funnelState(funnelId.toString(), "*"));
        deleteByPattern(RedisKeys.funnelVisitFired(funnelId.toString(), "*"));

        List<String> insightIds = jdbcTemplate.query(
                "SELECT id FROM insights WHERE funnel_id = ?", (rs, i) -> rs.getString("id"), funnelId);

        for (String insightId : insightIds) {
            deleteByPattern(RedisKeys.insightSent(insightId, "*"));
            deleteByPattern(RedisKeys.insightOptout(insightId, "*"));
            // pending anahtarında sıra TERS: pending_insight:{deviceId}:{insightId}
            deleteByPattern(RedisKeys.pendingInsight("*", insightId));
        }

        int deleted = jdbcTemplate.update("DELETE FROM insight_deliveries WHERE funnel_id = ?", funnelId);
        redis.delete(RedisKeys.funnelsCache(appId.toString()));

        log.info("Funnel restart — funnel={} insight={} silinen_teslimat={}", funnelId, insightIds.size(), deleted);
        return insightIds;
    }

    private void deleteByPattern(String pattern) {
        Set<String> keys = redis.keys(pattern);
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }
}
