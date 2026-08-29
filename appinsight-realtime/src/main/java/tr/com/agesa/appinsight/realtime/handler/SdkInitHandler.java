package tr.com.agesa.appinsight.realtime.handler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;
import tr.com.agesa.appinsight.common.error.AppException;
import tr.com.agesa.appinsight.realtime.gateway.SdkConnectionManager;
import tr.com.agesa.appinsight.realtime.service.InsightEngine;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code websocket/handlers/sdkInitHandler.ts} karşılığı — SDK el sıkışması.
 *
 * <p>Node'daki sıra birebir korunuyor, çünkü SDK bu sırayı bekliyor:
 * <ol>
 *   <li>api_key doğrula (app aktif olmalı)</li>
 *   <li>bundle_id doğrula — app'te o platform için bundle tanımlıysa eşleşmeli</li>
 *   <li>device upsert, session upsert</li>
 *   <li>bağlantıyı kaydet</li>
 *   <li>{@code init_ok} gönder, ardından {@code config_update}</li>
 *   <li>bekleyen insight varsa {@code pending_insights} gönder</li>
 * </ol>
 */
@Component
public class SdkInitHandler {

    private static final Logger log = LoggerFactory.getLogger(SdkInitHandler.class);

    private final JdbcTemplate jdbcTemplate;
    private final SdkConnectionManager connectionManager;
    private final InsightEngine insightEngine;
    private final ObjectMapper objectMapper;

    public SdkInitHandler(JdbcTemplate jdbcTemplate,
                          SdkConnectionManager connectionManager,
                          InsightEngine insightEngine,
                          ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.connectionManager = connectionManager;
        this.insightEngine = insightEngine;
        this.objectMapper = objectMapper;
    }

    public void handle(WebSocketSession session, JsonNode msg) throws Exception {
        String apiKey = text(msg, "api_key");
        JsonNode device = msg.path("device");
        String deviceId = text(device, "id");
        String platform = text(device, "platform");
        String sessionId = text(msg, "session_id");

        Map<String, Object> app = findAppByApiKey(apiKey);
        if (app == null) {
            throw new AppException("UNAUTHORIZED", "Invalid api_key", 401, null);
        }

        // bundle_id kontrolü: app'te o platform için tanımlıysa eşleşmeli. Tanımlı değilse
        // kontrol YAPILMAZ (Node'da da öyle) — yeni platformlar eklenirken bağlantı kesilmesin.
        Map<String, Object> bundleIds = readJson(String.valueOf(app.get("bundle_ids")));
        Object expectedBundleId = bundleIds.get(platform);
        if (expectedBundleId != null && !expectedBundleId.equals(text(msg, "bundle_id"))) {
            throw new AppException("UNAUTHORIZED", "Bundle ID mismatch", 401, null);
        }

        UUID appId = UUID.fromString(String.valueOf(app.get("id")));
        upsertDevice(appId, deviceId, device);
        upsertSession(sessionId, appId, deviceId, device);

        connectionManager.register(deviceId, new SdkConnectionManager.SdkConnection(
                session, appId.toString(), deviceId, sessionId, apiKey, platform, Instant.now()));

        send(session, Map.of("type", "init_ok", "app_id", appId.toString(), "session_id", sessionId));
        send(session, Map.of("type", "config_update", "config", readJson(String.valueOf(app.get("config")))));

        // Cihaz offline'ken biriken insight'lar — SDK listeyi alıp önbelleğe koyuyor ve
        // her birini hedef ekranına gelindiğinde gösteriyor.
        List<Map<String, Object>> pending = insightEngine.collectPendingForDevice(deviceId, appId.toString());
        if (!pending.isEmpty()) {
            send(session, Map.of("type", "pending_insights", "insights", pending));
            log.info("pending_insights gönderildi — device={} adet={}", deviceId, pending.size());
        }

        log.info("sdk_init tamam — device={} app={} platform={}", deviceId, appId, platform);
    }

    private Map<String, Object> findAppByApiKey(String apiKey) {
        List<Map<String, Object>> rows = jdbcTemplate.query("""
                SELECT id, bundle_ids, config FROM apps WHERE api_key = ? AND is_active = true
                """, (rs, i) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("bundle_ids", rs.getString("bundle_ids"));
            row.put("config", rs.getString("config"));
            return row;
        }, apiKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Node {@code deviceService.upsert}: unique(app_id, device_id) çakışmasında bilgiler tazelenir. */
    private void upsertDevice(UUID appId, String deviceId, JsonNode device) {
        jdbcTemplate.update("""
                INSERT INTO devices (id, app_id, device_id, platform, os_version, app_version, model, last_seen, metadata)
                VALUES (gen_random_uuid(), ?, ?, ?, ?, ?, ?, now(), '{}'::jsonb)
                ON CONFLICT (app_id, device_id) DO UPDATE SET
                  platform = EXCLUDED.platform, os_version = EXCLUDED.os_version,
                  app_version = EXCLUDED.app_version, model = EXCLUDED.model, last_seen = now()
                """, appId, deviceId, text(device, "platform"), text(device, "os_version"),
                text(device, "app_version"), text(device, "model"));
    }

    /** Node {@code sessionService.upsert}: {@code onConflictDoNothing} — mevcut oturum GÜNCELLENMEZ. */
    private void upsertSession(String sessionId, UUID appId, String deviceId, JsonNode device) {
        jdbcTemplate.update("""
                INSERT INTO sessions (id, app_id, device_id, platform, app_version, os_version, model, started_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now())
                ON CONFLICT (id) DO NOTHING
                """, sessionId, appId, deviceId, orEmpty(text(device, "platform")),
                orEmpty(text(device, "app_version")), orEmpty(text(device, "os_version")),
                orEmpty(text(device, "model")));
    }

    private void send(WebSocketSession session, Object message) throws Exception {
        synchronized (session) {
            session.sendMessage(new org.springframework.web.socket.TextMessage(
                    objectMapper.writeValueAsString(message)));
        }
    }

    private Map<String, Object> readJson(String raw) {
        try {
            return raw == null ? new LinkedHashMap<>() : objectMapper.readValue(raw, new TypeReference<>() {
            });
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
