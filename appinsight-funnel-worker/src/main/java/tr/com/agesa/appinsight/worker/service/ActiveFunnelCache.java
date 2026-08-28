package tr.com.agesa.appinsight.worker.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tr.com.agesa.appinsight.common.redis.RedisKeys;
import tr.com.agesa.appinsight.worker.config.WorkerProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Aktif funnel listesi — {@code services/funnelService.ts → getActiveFunnels} karşılığı.
 *
 * <p>Filtre Node ile aynı: {@code is_active} <b>ve</b> {@code starts_at} geçmiş (ya da null)
 * <b>ve</b> {@code expires_at} gelecek (ya da null). Sonuç {@code funnels_cache:{appId}}
 * anahtarında <b>60 saniye</b> tutulur; admin servisi funnel değiştiğinde bu anahtarı düşürüyor.
 *
 * <p><b>Node'da yapılıp burada YAPILMAYAN:</b> süresi dolmuş funnel'ları DB'de
 * {@code is_active=false}'a çekme. Bu bir YAZMA işlemi; gölge modda çalışan worker canlı veriyi
 * değiştirmemeli. Cutover'da eklenecek — {@code docs/BACKLOG.md}.
 */
@Component
public class ActiveFunnelCache {

    private static final Duration CACHE_TTL = Duration.ofSeconds(60);

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final String prefix;

    public ActiveFunnelCache(JdbcTemplate jdbcTemplate,
                             StringRedisTemplate redis,
                             ObjectMapper objectMapper,
                             WorkerProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.redis = redis;
        this.objectMapper = objectMapper;
        // Gölge modda ayrı anahtar: Node'un cache'ini ne okur ne bozarız.
        this.prefix = properties.dryRun() ? "shadow:" : "";
    }

    public List<Map<String, Object>> activeFunnels(UUID appId) {
        String cacheKey = prefix + RedisKeys.funnelsCache(appId.toString());

        String cached = redis.opsForValue().get(cacheKey);
        if (cached != null) {
            List<Map<String, Object>> parsed = readList(cached);
            if (parsed != null) {
                return parsed;
            }
        }

        List<Map<String, Object>> funnels = jdbcTemplate.query("""
                SELECT id, name, steps, global_timeout_ms, target_filter, trigger_mode
                FROM funnels
                WHERE app_id = ?
                  AND is_active = true
                  AND (starts_at IS NULL OR starts_at <= now())
                  AND (expires_at IS NULL OR expires_at > now())
                """, (rs, i) -> {
            Map<String, Object> funnel = new LinkedHashMap<>();
            funnel.put("id", rs.getString("id"));
            funnel.put("name", rs.getString("name"));
            funnel.put("steps", readList(rs.getString("steps")));
            funnel.put("globalTimeoutMs", rs.getInt("global_timeout_ms"));
            funnel.put("targetFilter", readMap(rs.getString("target_filter")));
            funnel.put("triggerMode", rs.getString("trigger_mode"));
            return funnel;
        }, appId);

        writeCache(cacheKey, funnels);
        return funnels;
    }

    private void writeCache(String cacheKey, List<Map<String, Object>> funnels) {
        try {
            redis.opsForValue().set(cacheKey, objectMapper.writeValueAsString(funnels), CACHE_TTL);
        } catch (Exception e) {
            // Cache yazılamazsa akış devam etmeli — her seferinde DB'ye gidilir.
        }
    }

    private List<Map<String, Object>> readList(String json) {
        try {
            return json == null ? new ArrayList<>() : objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, Object> readMap(String json) {
        try {
            return json == null ? new LinkedHashMap<>() : objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }
}
