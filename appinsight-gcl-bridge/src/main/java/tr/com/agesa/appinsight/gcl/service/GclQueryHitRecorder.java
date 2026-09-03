package tr.com.agesa.appinsight.gcl.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gelen GCL olayını aktif sorgularla eşleştirip {@code gcl_query_hits}'e yazar
 * ({@code gclBridge.ts → recordQueryHits}).
 *
 * <p>Bu iş <b>kritik değildir</b>: Node'da ack'ten SONRA, beklenmeden çalıştırılıyor. Sebebi
 * yorumda açık — hit yazımı ack'i bloklarsa DB havuzu tükendiğinde Pub/Sub mesajları yeniden
 * teslim etmeye başlar ve fırtına oluşur. Aynı sıra burada da korunuyor.
 *
 * <p>Sorgu listesi <b>30 saniye</b> cache'leniyor (Node ile aynı süre) — her olayda DB'ye
 * gitmemek için.
 */
@Component
public class GclQueryHitRecorder {

    private static final Logger log = LoggerFactory.getLogger(GclQueryHitRecorder.class);
    private static final long CACHE_TTL_MS = 30_000;

    private record CachedQueries(List<Map<String, String>> rows, long at) {
    }

    private final Map<String, CachedQueries> queryCache = new ConcurrentHashMap<>();
    private final JdbcTemplate jdbcTemplate;
    private final GclExpressionContext contextBuilder;
    private final ObjectMapper objectMapper;

    public GclQueryHitRecorder(JdbcTemplate jdbcTemplate,
                               GclExpressionContext contextBuilder,
                               ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.contextBuilder = contextBuilder;
        this.objectMapper = objectMapper;
    }

    public void record(String appId, Map<String, String> event, Map<String, Object> raw) {
        List<Map<String, String>> queries = activeQueries(appId);
        if (queries.isEmpty()) {
            return;
        }

        Map<String, String> ctx = contextBuilder.build(event);
        List<Map<String, String>> hits = queries.stream()
                .filter(q -> contextBuilder.matches(q.get("expression"), ctx))
                .toList();
        if (hits.isEmpty()) {
            return;
        }

        // Kaydedilen payload GCL zarfının tamamı değil: severity + timestamp + jsonPayload
        // alanları düzleştirilmiş hâlde birleştiriliyor (Node ile aynı).
        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("severity", raw.get("severity"));
        eventData.put("timestamp", raw.get("timestamp"));
        Object payload = raw.get("jsonPayload");
        if (payload instanceof Map<?, ?> m) {
            m.forEach((k, v) -> eventData.put(String.valueOf(k), v));
        }

        Timestamp ts = new Timestamp(Long.parseLong(event.get("ts")));
        for (Map<String, String> hit : hits) {
            jdbcTemplate.update("""
                    INSERT INTO gcl_query_hits (id, query_id, app_id, device_id, ts, event_data, created_at)
                    VALUES (gen_random_uuid(), ?::uuid, ?::uuid, ?, ?, ?::jsonb, now())
                    """, hit.get("id"), appId, event.get("device_id"), ts, toJson(eventData));
        }
        log.debug("GCL query hit — app={} device={} adet={}", appId, event.get("device_id"), hits.size());
    }

    private List<Map<String, String>> activeQueries(String appId) {
        CachedQueries cached = queryCache.get(appId);
        if (cached != null && System.currentTimeMillis() - cached.at() < CACHE_TTL_MS) {
            return cached.rows();
        }
        List<Map<String, String>> rows = jdbcTemplate.query("""
                SELECT id, expression FROM gcl_queries WHERE app_id = ?::uuid AND is_active = true
                """, (rs, i) -> Map.of("id", rs.getString("id"), "expression", rs.getString("expression")), appId);
        queryCache.put(appId, new CachedQueries(rows, System.currentTimeMillis()));
        return rows;
    }

    private String toJson(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }

    /** Test/geliştirme için cache'i düşürür. */
    void invalidateCache(UUID appId) {
        queryCache.remove(appId.toString());
    }

    @SuppressWarnings("unused")
    private Map<String, Object> parse(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return Map.of();
        }
    }
}
