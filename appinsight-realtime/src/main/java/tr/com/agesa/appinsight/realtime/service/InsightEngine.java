package tr.com.agesa.appinsight.realtime.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tr.com.agesa.appinsight.common.filter.FilterEvaluator;
import tr.com.agesa.appinsight.common.redis.RedisKeys;
import tr.com.agesa.appinsight.realtime.gateway.SdkConnectionManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code services/insightEngine.ts} karşılığı — insight'ın cihaza ulaşmasından sorumlu motor.
 *
 * <p>Bir insight gönderilmeden önce <b>dört kapıdan</b> geçer; sırası önemlidir çünkü her biri
 * erken çıkış yapar:
 * <ol>
 *   <li>Funnel hedef filtresi (cihaz platform/sürüm uyuyor mu)</li>
 *   <li>Kalıcı opt-out ({@code insight_optout})</li>
 *   <li>Frekans penceresi ({@code insight_sent} sayacı)</li>
 *   <li>{@code allowedScreensOnPush} — cihaz o an doğru ekranda mı (yalnız SDK funnel'larında)</li>
 * </ol>
 *
 * <p>Cihaz bağlı değilse insight kaybolmaz: {@code pending_insight} kuyruğuna 24 saatliğine
 * yazılır ve sonraki {@code sdk_init}'te teslim edilir.
 */
@Service
public class InsightEngine {

    private static final Logger log = LoggerFactory.getLogger(InsightEngine.class);

    /** Node: push başarısız olursa 300ms sonra BİR kez daha denenir. */
    private static final long RETRY_DELAY_MS = 300;
    /** Pending kuyruğu 24 saat yaşar. */
    private static final Duration PENDING_TTL = Duration.ofHours(24);
    /** Frekans penceresi verilmemişse sayaç bir yıl yaşar (pratikte "bir kez"). */
    private static final long DEFAULT_FREQUENCY_TTL_SEC = 365L * 24 * 3600;

    private final JdbcTemplate jdbcTemplate;
    private final JdbcTemplate timescaleJdbcTemplate;
    private final StringRedisTemplate redis;
    private final SdkConnectionManager connectionManager;
    private final ObjectMapper objectMapper;

    public InsightEngine(JdbcTemplate jdbcTemplate,
                         @Qualifier("timescaleJdbcTemplate") JdbcTemplate timescaleJdbcTemplate,
                         StringRedisTemplate redis,
                         SdkConnectionManager connectionManager,
                         ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.timescaleJdbcTemplate = timescaleJdbcTemplate;
        this.redis = redis;
        this.connectionManager = connectionManager;
        this.objectMapper = objectMapper;
    }

    /** Funnel tamamlandığında çağrılır — o funnel'a bağlı AKTİF insight'lar gönderilir. */
    public void evaluate(TriggerContext ctx) {
        List<Map<String, Object>> activeInsights = jdbcTemplate.query("""
                SELECT * FROM insights
                WHERE funnel_id = ?::uuid AND app_id = ?::uuid AND status = 'active'
                """, this::mapInsight, ctx.funnelId(), ctx.appId());

        for (Map<String, Object> insight : activeInsights) {
            dispatch(insight, ctx.deviceId(), ctx);
        }
    }

    /** Operatörün elle gönderimi ({@code POST /insights/:id/send}). */
    public Map<String, Integer> sendManual(UUID appId, UUID insightId, Map<String, Object> target) {
        List<Map<String, Object>> rows = jdbcTemplate.query(
                "SELECT * FROM insights WHERE id = ? AND app_id = ?", this::mapInsight, insightId, appId);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Insight not found");
        }

        int sent = 0;
        int failed = 0;
        for (String deviceId : resolveTargetDevices(appId.toString(), target)) {
            if (pushToDevice(deviceId, rows.get(0), false, null)) {
                recordDelivery(rows.get(0), deviceId, "delivered", null);
                recordSent(rows.get(0), deviceId);
                sent++;
            } else {
                failed++;
            }
        }
        return Map.of("sent", sent, "failed", failed);
    }

    public void dispatch(Map<String, Object> insight, String deviceId, TriggerContext ctx) {
        String insightId = String.valueOf(insight.get("id"));

        // 1) Funnel hedef filtresi
        Map<String, Object> funnelFilter = ctx == null ? null : funnelFilter(ctx.funnelId());
        if (ctx != null && funnelFilter != null && !deviceMatchesFilter(ctx.appId(), deviceId, funnelFilter)) {
            log.debug("Cihaz funnel hedefi dışında — device={} insight={}", deviceId, insightId);
            return;
        }

        // 2) Kalıcı opt-out
        if (Boolean.TRUE.equals(redis.hasKey(RedisKeys.insightOptout(insightId, deviceId)))) {
            log.debug("Cihaz opt-out — device={} insight={}", deviceId, insightId);
            return;
        }

        // 3) Frekans
        if (!frequencyAllows(insight, deviceId)) {
            log.debug("Frekans sınırı — device={} insight={}", deviceId, insightId);
            return;
        }

        // 4) Ekran kontrolü — YALNIZ SDK funnel'larında. GCL'de atlanır çünkü push anında
        //    cihazın hangi ekranda olduğu bilinmiyor; SDK target_screens'i alıp doğru ekranda gösteriyor.
        if (ctx != null && !"gcl".equals(ctx.source())) {
            List<String> allowedScreens = stringList(funnelFilter == null ? null : funnelFilter.get("allowedScreensOnPush"));
            if (!allowedScreens.isEmpty()) {
                String currentScreen = currentScreenOf(deviceId);
                if (currentScreen == null || !allowedScreens.contains(currentScreen)) {
                    log.info("Cihaz gerekli ekranda değil — device={} ekran={} izinli={}",
                            deviceId, currentScreen, allowedScreens);
                    return;
                }
            }
        }

        // Insight'ın kendi target_screens'i yoksa VE tetikleyici SDK funnel'ıysa ekran kontrolü
        // atlanır (push anında zaten doğru ekranda olduğu doğrulandı).
        boolean skipTargetScreen = ctx != null && !"gcl".equals(ctx.source())
                && stringList(insight.get("targetScreens")).isEmpty();

        boolean success = pushToDevice(deviceId, insight, skipTargetScreen, ctx == null ? null : ctx.gclPayloads());
        if (!success) {
            sleep(RETRY_DELAY_MS);
            success = pushToDevice(deviceId, insight, skipTargetScreen, ctx == null ? null : ctx.gclPayloads());
            if (success) {
                log.info("Push ikinci denemede başarılı — device={} insight={}", deviceId, insightId);
            }
        }

        if (success) {
            recordDelivery(insight, deviceId, "delivered", ctx);
            recordSent(insight, deviceId);
        } else {
            // Cihaz offline — kaybolmasın, sonraki sdk_init'te teslim edilecek
            redis.opsForValue().set(RedisKeys.pendingInsight(deviceId, insightId), insightId, PENDING_TTL);
            log.info("Insight pending kuyruğuna alındı — device={} insight={}", deviceId, insightId);
        }
    }

    /**
     * {@code sdk_init}'te çağrılır: cihazın bekleyen insight'larını toplar ve <b>teslim edilmiş
     * sayar</b>. SDK listeyi alır, önbelleğe koyar ve her birini doğru ekranda gösterir.
     *
     * <p>Toplarken üç kapı yeniden uygulanır (opt-out, insight hâlâ aktif mi, frekans) — cihaz
     * offline'ken durum değişmiş olabilir. Elenen anahtarlar da silinir.
     */
    public List<Map<String, Object>> collectPendingForDevice(String deviceId, String appId) {
        var keys = redis.keys(RedisKeys.pendingInsight(deviceId, "*"));
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (String key : keys) {
            String insightId = key.substring(key.lastIndexOf(':') + 1);

            List<Map<String, Object>> rows = jdbcTemplate.query("""
                    SELECT * FROM insights WHERE id = ?::uuid AND app_id = ?::uuid AND status = 'active'
                    """, this::mapInsight, insightId, appId);

            if (rows.isEmpty()
                    || Boolean.TRUE.equals(redis.hasKey(RedisKeys.insightOptout(insightId, deviceId)))
                    || !frequencyAllows(rows.get(0), deviceId)) {
                redis.delete(key);
                continue;
            }

            Map<String, Object> insight = rows.get(0);
            redis.delete(key);
            recordDelivery(insight, deviceId, "delivered", null);
            recordSent(insight, deviceId);
            // DİKKAT: pending listesindeki öğelerde `type` alanı YOKTUR — insight_push
            // mesajından farklı olarak burada sarmalayıcı mesaj tipi taşınmıyor (Node ile aynı).
            result.add(insightBody(insight, false, null));
        }

        log.info("Bekleyen insight toplandı — device={} adet={}", deviceId, result.size());
        return result;
    }

    // ── Push ────────────────────────────────────────────────────────────────

    /**
     * Tek cihaza {@code insight_push}. Bağlantı yoksa/kapalıysa {@code false}.
     *
     * <p><b>Alan atlama kuralı kritik:</b> Node boş değerleri {@code undefined} yapıyor ve
     * JSON.stringify onları hiç yazmıyor. SDK bu alanların YOKLUĞUNA göre davranıyor
     * (ör. {@code target_screens} yoksa insight hemen gösterilir). Boş string/obje göndermek
     * davranışı değiştirirdi.
     */
    boolean pushToDevice(String deviceId, Map<String, Object> insight, boolean skipTargetScreen,
                         Map<String, Object> gclPayloads) {
        return connectionManager.sendTo(deviceId, insightPayload(insight, skipTargetScreen, gclPayloads));
    }

    /** {@code insight_push} mesajı — gövde + {@code type} sarmalayıcısı. */
    private Map<String, Object> insightPayload(Map<String, Object> insight, boolean skipTargetScreen,
                                               Map<String, Object> gclPayloads) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "insight_push");
        message.putAll(insightBody(insight, skipTargetScreen, gclPayloads));
        return message;
    }

    /** Insight gövdesi — hem push mesajında hem pending listesinde kullanılır. */
    private Map<String, Object> insightBody(Map<String, Object> insight, boolean skipTargetScreen,
                                            Map<String, Object> gclPayloads) {
        Map<String, String> payload = resolveGclPayload(insight, gclPayloads);

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("insight_id", String.valueOf(insight.get("id")));
        message.put("title", interpolate(String.valueOf(insight.get("title")), payload));

        String body = interpolate(str(insight.get("body")), payload);
        putIfPresent(message, "body", body == null || body.isEmpty() ? null : body);
        putIfPresent(message, "data", emptyToNull(insight.get("data")));
        if (!skipTargetScreen) {
            List<String> screens = stringList(insight.get("targetScreens"));
            putIfPresent(message, "target_screens", screens.isEmpty() ? null : screens);
        }
        putIfPresent(message, "display", emptyToNull(insight.get("display")));
        putIfPresent(message, "action", emptyToNull(insight.get("action")));
        message.put("force", true);
        // SDK aksiyon sonrası YEREL opt-out yazıyor ve bir daha göstermiyor. Sıklık ayarı
        // "her seferinde göster" ise bunu yapmamalı — ama SDK insight'ın sıklığını bilmiyor,
        // sunucunun söylemesi gerekiyor. Alan YALNIZ true olduğunda yazılır: eski SDK
        // sürümleri bilmediği alanı yok sayar, davranışları değişmez.
        if (!showsOnce(insight)) {
            message.put("skip_optout", true);
        }
        return message;
    }

    /**
     * Insight "cihaz başına bir kez" mi gösteriliyor?
     *
     * <p>Portal iki seçenek sunuyor: "1 kez göster" ({@code maxPerDevice = 1}) ve
     * "her seferinde göster" ({@code maxPerDevice = 9999}). Aksiyon sonrası kalıcı susturma
     * yalnız birincisinde anlamlı; ikincisinde operatörün açık seçimini ezerdi.
     */
    @SuppressWarnings("unchecked")
    static boolean showsOnce(Map<String, Object> insight) {
        Object raw = insight.get("frequency");
        if (!(raw instanceof Map<?, ?> map)) {
            return true;   // frekans tanımsızsa eski davranış: tek gösterim
        }
        Map<String, Object> frequency = (Map<String, Object>) map;
        return longValue(frequency.get("maxPerDevice"),
                longValue(frequency.get("max_per_device"), 1)) <= 1;
    }

    /** {@code {{alan}}} yer tutucularını GCL payload'ından doldurur. */
    static String interpolate(String template, Map<String, String> payload) {
        if (template == null || payload == null || payload.isEmpty()) {
            return template;
        }
        String result = template;
        for (Map.Entry<String, String> e : payload.entrySet()) {
            result = result.replace("{{" + e.getKey() + "}}", e.getValue() == null ? "" : e.getValue());
        }
        return result;
    }

    /** Insight'ın {@code gclDataStep}'i hangi adımın payload'ını kullanacağını söyler; yoksa sonuncusu. */
    @SuppressWarnings("unchecked")
    private Map<String, String> resolveGclPayload(Map<String, Object> insight, Map<String, Object> gclPayloads) {
        if (gclPayloads == null || gclPayloads.isEmpty()) {
            return null;
        }
        Object step = insight.get("gclDataStep");
        if (step != null) {
            Object exact = gclPayloads.get(String.valueOf(step));
            if (exact instanceof Map<?, ?> m) {
                return (Map<String, String>) m;
            }
        }
        return gclPayloads.values().stream()
                .filter(Map.class::isInstance)
                .map(v -> (Map<String, String>) v)
                .reduce((first, second) -> second)
                .orElse(null);
    }

    // ── Hedef çözümleme ─────────────────────────────────────────────────────

    List<String> resolveTargetDevices(String appId, Map<String, Object> target) {
        String type = target == null ? "all" : String.valueOf(target.getOrDefault("type", "all"));
        return switch (type) {
            case "platform" -> connectionManager.connectedDeviceIds(appId).stream()
                    .filter(id -> {
                        var conn = connectionManager.get(id);
                        return conn != null && conn.platform().equals(target.get("platform"));
                    })
                    .toList();
            case "device" -> List.of(String.valueOf(target.get("device_id")));
            case "devices" -> stringList(target.get("device_ids"));
            // "filter" TEK İSTİSNA: bağlı olma şartı yok, DB'den seçiyor. Diğer tipler yalnız
            // o an açık WS bağlantısı olan cihazları döndürüyor.
            case "filter" -> devicesByFilter(appId, asMap(target.get("filter")));
            // "all" → yalnız BAĞLI cihazlar (tüm kayıtlı cihazlar değil)
            default -> connectionManager.connectedDeviceIds(appId);
        };
    }


    /**
     * {@code deviceService.listByFilter} karşılığı — {@code filter} hedef tipi için.
     *
     * <p>Node tüm cihazları çekip bellekte süzüyor; burada da aynı yaklaşım korunuyor çünkü
     * sürüm eşleşmesi SQL {@code LIKE} ile birebir aynı davranmıyor: {@code *} karakteri
     * kırpılıp <b>ön ek</b> araması yapılıyor ({@code "18.*"} → {@code "18."} ile başlayanlar).
     * Filtre alanı boşsa o kriter uygulanmaz.
     */
    private List<String> devicesByFilter(String appId, Map<String, Object> filter) {
        List<Map<String, String>> devices = jdbcTemplate.query("""
                SELECT device_id, platform, os_version, app_version FROM devices WHERE app_id = ?::uuid
                """, (rs, i) -> Map.of(
                        "deviceId", nullToEmpty(rs.getString("device_id")),
                        "platform", nullToEmpty(rs.getString("platform")),
                        "osVersion", nullToEmpty(rs.getString("os_version")),
                        "appVersion", nullToEmpty(rs.getString("app_version"))),
                appId);

        String platform = str(filter.get("platform"));
        String osVersion = str(filter.get("osVersion"));
        String appVersion = str(filter.get("appVersion"));
        String osVersionOp = str(filter.get("osVersionOp"));
        String appVersionOp = str(filter.get("appVersionOp"));

        return devices.stream()
                .filter(d -> platform == null || platform.isEmpty() || platform.equals(d.get("platform")))
                .filter(d -> versionMatches(osVersion, osVersionOp, d.get("osVersion")))
                .filter(d -> versionMatches(appVersion, appVersionOp, d.get("appVersion")))
                .map(d -> d.get("deviceId"))
                .toList();
    }

    /**
     * Sürüm ölçütü. Operatör VERİLMEZSE eski davranış korunur: ön ek eşleşmesi.
     *
     * <p>Geriye dönük uyum bilinçli — mevcut funnel hedef filtreleri ve Node tarafı
     * operatörsüz, ön ek mantığıyla çalışıyor ({@code "3.6"} → 3.6.x). Operatör eklemek
     * onları etkilemesin diye ayrı bir yol.
     *
     * <p>Operatör verilirse karşılaştırma {@link FilterEvaluator#versionMatches} üzerinden
     * yapılır — funnel ifadelerindeki {@code appVersion < "3.9.1"} ile AYNI mantık.
     */
    private static boolean versionMatches(String expected, String op, String actual) {
        if (expected == null || expected.isEmpty()) {
            return true;
        }
        if (op == null || op.isEmpty()) {
            return prefixMatches(expected, actual);
        }
        return FilterEvaluator.versionMatches(actual, op, expected);
    }

    // ── Frekans ─────────────────────────────────────────────────────────────

    /** {@code insight_sent} sayacı {@code maxPerDevice}'a ulaştıysa gönderilmez. */
    private boolean frequencyAllows(Map<String, Object> insight, String deviceId) {
        Map<String, Object> frequency = asMap(insight.get("frequency"));
        if (frequency.isEmpty()) {
            return true;
        }
        String current = redis.opsForValue().get(RedisKeys.insightSent(String.valueOf(insight.get("id")), deviceId));
        if (current == null) {
            return true;
        }
        long max = longValue(frequency.get("maxPerDevice"), longValue(frequency.get("max_per_device"), 1));
        return Long.parseLong(current) < max;
    }

    /**
     * Sayacı artırır. TTL yalnızca ilk yazımda kurulur ({@code ttl == -1} kontrolü) — böylece
     * pencere kayan değil, sabit kalır.
     */
    private void recordSent(Map<String, Object> insight, String deviceId) {
        String key = RedisKeys.insightSent(String.valueOf(insight.get("id")), deviceId);
        redis.opsForValue().increment(key);

        Long ttl = redis.getExpire(key);
        if (ttl != null && ttl == -1) {
            Map<String, Object> frequency = asMap(insight.get("frequency"));
            long windowHours = longValue(frequency.get("windowHours"), longValue(frequency.get("window_hours"), 0));
            long seconds = windowHours > 0 ? windowHours * 3600 : DEFAULT_FREQUENCY_TTL_SEC;
            redis.expire(key, Duration.ofSeconds(seconds));
        }
    }

    // ── Kayıt ───────────────────────────────────────────────────────────────

    private void recordDelivery(Map<String, Object> insight, String deviceId, String status, TriggerContext ctx) {
        String funnelId = ctx != null ? ctx.funnelId() : str(insight.get("funnelId"));
        jdbcTemplate.update("""
                INSERT INTO insight_deliveries (id, insight_id, app_id, device_id, status, funnel_id, trigger_ctx, delivered_at)
                VALUES (gen_random_uuid(), ?::uuid, ?::uuid, ?, ?, ?::uuid, ?::jsonb, now())
                """,
                String.valueOf(insight.get("id")), String.valueOf(insight.get("appId")), deviceId, status,
                funnelId, toJson(ctx));
    }

    // ── Yardımcılar ─────────────────────────────────────────────────────────

    private Map<String, Object> funnelFilter(String funnelId) {
        List<Map<String, Object>> rows = jdbcTemplate.query(
                "SELECT target_filter FROM funnels WHERE id = ?::uuid",
                (rs, i) -> asMap(rs.getString("target_filter")), funnelId);
        if (rows.isEmpty() || rows.get(0).isEmpty()) {
            return null;
        }
        return rows.get(0);
    }

    /** Platform tam eşitlik; sürümler {@code *} kırpılıp ÖN EK olarak karşılaştırılır. */
    private boolean deviceMatchesFilter(String appId, String deviceId, Map<String, Object> filter) {
        List<Map<String, String>> rows = jdbcTemplate.query("""
                SELECT platform, os_version, app_version FROM devices WHERE app_id = ?::uuid AND device_id = ?
                """, (rs, i) -> Map.of(
                        "platform", nullToEmpty(rs.getString("platform")),
                        "osVersion", nullToEmpty(rs.getString("os_version")),
                        "appVersion", nullToEmpty(rs.getString("app_version"))),
                appId, deviceId);

        if (rows.isEmpty()) {
            return false;   // Node: cihaz kaydı yoksa eşleşme YOK
        }
        Map<String, String> device = rows.get(0);

        String platform = str(filter.get("platform"));
        if (platform != null && !platform.isEmpty() && !platform.equals(device.get("platform"))) {
            return false;
        }
        // Operatörlü sürüm ölçütü — elle gönderimdeki devicesByFilter ile AYNI mantık,
        // böylece "3.9.0 altı" funnel tetiklemesinde de elle gönderimde de aynı sonucu verir.
        return versionMatches(str(filter.get("osVersion")), str(filter.get("osVersionOp")), device.get("osVersion"))
                && versionMatches(str(filter.get("appVersion")), str(filter.get("appVersionOp")), device.get("appVersion"));
    }

    private static boolean prefixMatches(String pattern, String actual) {
        if (pattern == null || pattern.isEmpty()) {
            return true;
        }
        return actual.startsWith(pattern.replace("*", ""));
    }

    /** Cihazın en son {@code appeared} ettiği ekran (TimescaleDB). */
    private String currentScreenOf(String deviceId) {
        List<String> rows = timescaleJdbcTemplate.query("""
                SELECT screen_name FROM screen_events
                WHERE device_id = ? AND event_type = 'appeared'
                ORDER BY time DESC LIMIT 1
                """, (rs, i) -> rs.getString("screen_name"), deviceId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> mapInsight(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        Map<String, Object> insight = new LinkedHashMap<>();
        insight.put("id", rs.getString("id"));
        insight.put("appId", rs.getString("app_id"));
        insight.put("funnelId", rs.getString("funnel_id"));
        insight.put("title", rs.getString("title"));
        insight.put("body", rs.getString("body"));
        insight.put("display", asMap(rs.getString("display")));
        insight.put("action", asMap(rs.getString("action")));
        insight.put("data", asMap(rs.getString("data")));
        insight.put("targetScreens", asList(rs.getString("target_screens")));
        insight.put("frequency", asMap(rs.getString("frequency")));
        insight.put("gclDataStep", rs.getObject("gcl_data_step"));
        return insight;
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static Object emptyToNull(Object value) {
        return value instanceof Map<?, ?> m && m.isEmpty() ? null : value;
    }

    private Map<String, Object> asMap(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked") Map<String, Object> cast = (Map<String, Object>) m;
            return cast;
        }
        try {
            return raw == null ? new LinkedHashMap<>()
                    : objectMapper.readValue(String.valueOf(raw), new TypeReference<>() {
                    });
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private List<String> asList(String raw) {
        try {
            return raw == null ? List.of() : objectMapper.readValue(raw, new TypeReference<>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value) {
        if (value instanceof List<?> list) {
            return (List<String>) list;
        }
        return List.of();
    }

    private String toJson(TriggerContext ctx) {
        try {
            return objectMapper.writeValueAsString(ctx == null ? Map.of() : ctx);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static long longValue(Object value, long fallback) {
        return value instanceof Number n ? n.longValue() : fallback;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
