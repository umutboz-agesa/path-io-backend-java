package tr.com.agesa.appinsight.realtime.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.data.redis.connection.stream.StreamRecords;
import static org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import tr.com.agesa.appinsight.common.redis.RedisKeys;
import tr.com.agesa.appinsight.realtime.gateway.SdkConnectionManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code websocket/messageRouter.ts} içindeki sdk_init dışı mesaj işleyicileri.
 */
@Component
public class SdkMessageHandler {

    /** Akışta tutulacak yaklaşık mesaj sayısı — tampon, arşiv değil. */
    private static final long STREAM_MAX_LEN = 50_000L;

    private static final Logger log = LoggerFactory.getLogger(SdkMessageHandler.class);

    /** {@code action_clicked} bu iki aksiyon tipinde opt-out YAZMAZ — insight tekrar gösterilebilmeli. */
    private static final List<String> NO_OPTOUT_ACTION_TYPES = List.of("return_to", "set_value");

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbcTemplate;
    private final SdkConnectionManager connectionManager;
    private final ObjectMapper objectMapper;

    public SdkMessageHandler(StringRedisTemplate redis,
                             JdbcTemplate jdbcTemplate,
                             SdkConnectionManager connectionManager,
                             ObjectMapper objectMapper) {
        this.redis = redis;
        this.jdbcTemplate = jdbcTemplate;
        this.connectionManager = connectionManager;
        this.objectMapper = objectMapper;
    }

    /** Ekran eventi Redis Stream'e yazılır; işlemeyi funnel-worker yapar (Faz 2). */
    public void handleScreenEvent(WebSocketSession session, JsonNode msg) {
        SdkConnectionManager.SdkConnection conn = connectionManager.findBySession(session);
        if (conn == null) {
            return;   // sdk_init olmadan gelen event yok sayılır
        }
        JsonNode payload = msg.path("payload");

        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("device_id", conn.deviceId());
        fields.put("session_id", conn.sessionId());
        fields.put("screen", payload.path("screen").asText(""));
        fields.put("event", payload.path("event").asText(""));
        fields.put("ts", String.valueOf(payload.path("ts").asLong(System.currentTimeMillis())));
        fields.put("duration", String.valueOf(payload.path("duration_ms").asLong(0)));
        fields.put("platform", conn.platform());
        fields.put("props", toJson(payload.path("props")));

        // MAXLEN ~ : akış tüketildikten sonra da büyümeye devam ediyor; sınır olmadan
        // Redis belleği sürekli şişer. Tüketici gerçek zamanlı okuduğu için bu yalnız
        // çökme/yeniden başlatma tamponu.
        redis.opsForStream().add(
                StreamRecords.mapBacked(fields).withStreamKey(RedisKeys.events(conn.appId())),
                XAddOptions.maxlen(STREAM_MAX_LEN).approximateTrimming(true));
    }

    /**
     * Kullanıcı aksiyonu. {@code action_clicked} ayrıca kalıcı opt-out yazar — ama
     * {@code return_to} ve {@code set_value} aksiyon tiplerinde YAZMAZ (insight tekrar
     * gösterilebilmeli).
     */
    public void handleInsightAction(JsonNode msg) {
        String insightId = msg.path("insight_id").asText(null);
        String deviceId = msg.path("device_id").asText(null);
        String action = msg.path("action").asText(null);
        if (insightId == null || deviceId == null || action == null) {
            return;
        }

        recordDeliveryAction(insightId, deviceId, action);

        if ("action_clicked".equals(action) && shouldOptOutOnAction(insightId)) {
            redis.opsForValue().set(RedisKeys.insightOptout(insightId, deviceId), "1");
        }
        log.info("insight_action — insight={} device={} action={}", insightId, deviceId, action);
    }

    /**
     * Aksiyona tıklamak bu insight'ı kalıcı olarak susturmalı mı?
     *
     * <p><b>İki koşul birden:</b>
     * <ol>
     *   <li>Sıklık ayarı "1 kez göster" olmalı. "Her seferinde göster" seçiliyse susturmak
     *       operatörün açık seçimini sessizce ezerdi — ayar hiç uygulanmazdı, çünkü opt-out
     *       kapısı frekans kapısından ÖNCE çalışıyor.</li>
     *   <li>Aksiyon tipi tekrarlanabilir olmamalı ({@code return_to}, {@code set_value}).</li>
     * </ol>
     *
     * <p>Frekans okunamazsa eski davranış: sustur.
     */
    private boolean shouldOptOutOnAction(String insightId) {
        if (NO_OPTOUT_ACTION_TYPES.contains(actionTypeOf(insightId))) {
            return false;
        }
        try {
            Long max = jdbcTemplate.queryForObject(
                    "SELECT coalesce((frequency->>'maxPerDevice')::bigint, 1) FROM insights WHERE id = ?::uuid",
                    Long.class, insightId);
            return max == null || max <= 1;
        } catch (Exception e) {
            log.warn("Sıklık ayarı okunamadı, eski davranış uygulanıyor — insight={}", insightId);
            return true;
        }
    }

    public void handleInsightOptout(JsonNode msg) {
        String insightId = msg.path("insight_id").asText(null);
        String deviceId = msg.path("device_id").asText(null);
        if (insightId == null || deviceId == null) {
            return;
        }
        redis.opsForValue().set(RedisKeys.insightOptout(insightId, deviceId), "1");
        recordDeliveryAction(insightId, deviceId, "permanent_dismiss");
        log.info("insight_optout — insight={} device={}", insightId, deviceId);
    }

    /** SDK'nın bildirdiği UI elemanı; unique(app_id, key, platform) üzerinden upsert. */
    public void handleMemberRegister(WebSocketSession session, JsonNode msg) {
        SdkConnectionManager.SdkConnection conn = connectionManager.findBySession(session);
        if (conn == null) {
            return;
        }
        jdbcTemplate.update("""
                INSERT INTO app_members (id, app_id, key, label, element_type, screen, platform, last_registered_at, created_at)
                VALUES (gen_random_uuid(), ?, ?, ?, ?, ?, ?, now(), now())
                ON CONFLICT (app_id, key, platform) DO UPDATE SET
                  label = EXCLUDED.label, element_type = EXCLUDED.element_type,
                  screen = EXCLUDED.screen, last_registered_at = now()
                """,
                UUID.fromString(conn.appId()),
                msg.path("key").asText(""),
                msg.path("label").asText(null),
                msg.path("element_type").asText("input"),
                msg.path("screen").asText(""),
                conn.platform());
    }

    /** Bağlantı kapandığında oturumu kapat (Node: {@code sessionService.end}). */
    public void endSession(String sessionId) {
        try {
            jdbcTemplate.update("UPDATE sessions SET ended_at = now() WHERE id = ? AND ended_at IS NULL", sessionId);
        } catch (Exception e) {
            log.warn("Oturum kapatılamadı: {}", sessionId);
        }
    }

    /** En son teslimat kaydına aksiyonu işler. */
    private void recordDeliveryAction(String insightId, String deviceId, String action) {
        String column = "action_clicked".equals(action) ? "action_clicked_at" : "interacted_at";
        jdbcTemplate.update("""
                UPDATE insight_deliveries SET user_action = ?, %s = now()
                WHERE id = (
                  SELECT id FROM insight_deliveries
                  WHERE insight_id = ?::uuid AND device_id = ?
                  ORDER BY delivered_at DESC LIMIT 1
                )
                """.formatted(column), action, insightId, deviceId);
    }

    private String actionTypeOf(String insightId) {
        List<String> types = jdbcTemplate.query(
                "SELECT action->>'type' AS t FROM insights WHERE id = ?::uuid",
                (rs, i) -> rs.getString("t"), insightId);
        return types.isEmpty() ? null : types.get(0);
    }

    private String toJson(JsonNode node) {
        try {
            return node.isMissingNode() || node.isNull() ? "{}" : objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            return "{}";
        }
    }
}
