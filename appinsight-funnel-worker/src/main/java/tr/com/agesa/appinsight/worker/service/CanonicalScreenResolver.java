package tr.com.agesa.appinsight.worker.service;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Ham ekran adını kanonik ada çevirir — {@code services/screenService.ts → getCanonical}.
 *
 * <p>Funnel adımları kanonik adla eşleştirilir: portalde birden çok ham ekran adı
 * ({@code HomeViewController}, {@code HomeActivity}) tek bir kanonik ad altında gruplanabiliyor.
 * Matcher'a ham ad verilirse gruplanmış funnel'lar eşleşmez.
 *
 * <p>Çözüm sırası Node ile aynı: {@code canonicalName} → {@code displayName} → ham ad.
 * Sonuç {@code screen_canonical:{appId}:{name}:{platform}} anahtarında 5 dakika cache'lenir;
 * portalden kanonik ad değiştirildiğinde admin servisi bu anahtarı düşürüyor.
 */
@Component
public class CanonicalScreenResolver {

    /** Node: {@code CACHE_TTL = 300} (5 dakika). */
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final String CACHE_KEY = "screen_canonical:%s:%s:%s";

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbcTemplate;

    public CanonicalScreenResolver(StringRedisTemplate redis, JdbcTemplate jdbcTemplate) {
        this.redis = redis;
        this.jdbcTemplate = jdbcTemplate;
    }

    public String resolve(UUID appId, String rawName, String platform) {
        String safePlatform = platform == null ? "" : platform;
        String cacheKey = CACHE_KEY.formatted(appId, rawName, safePlatform);

        String cached = redis.opsForValue().get(cacheKey);
        if (cached != null) {
            return cached;
        }

        List<String> rows = jdbcTemplate.query("""
                SELECT COALESCE(canonical_name, display_name) AS canonical
                FROM screens
                WHERE app_id = ? AND name = ? AND platform = ?
                """, (rs, i) -> rs.getString("canonical"), appId, rawName, safePlatform);

        String canonical = rows.isEmpty() || rows.get(0) == null ? rawName : rows.get(0);
        redis.opsForValue().set(cacheKey, canonical, CACHE_TTL);
        return canonical;
    }
}
