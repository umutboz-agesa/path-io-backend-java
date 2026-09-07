package tr.com.agesa.appinsight.realtime.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code websocket/sdkConnectionManager.ts} karşılığı — cihaz → açık WS oturumu haritası.
 *
 * <h2>Yol haritasının bir numaralı riski (§3.4)</h2>
 * Bu harita <b>in-memory</b>. Servis yeniden başladığında sıfırlanır (Node'da da öyle;
 * SDK yeniden bağlanınca {@code sdk_init} ile pending kuyruğu boşaltılır). Asıl risk
 * ölçeklemede: birden fazla replika çalışırsa bir cihazın bağlantısı <b>yalnız tek
 * replikada</b> olur ve diğer replikadan yapılan push cihaza ulaşmaz.
 *
 * <p>Bu yüzden başlangıçta <b>tek replika</b> çalıştırılır. Parite kanıtlandıktan sonra
 * Redis Pub/Sub fan-out'a geçilecek: her replika kanalı dinler, bağlantıya sahip olan gönderir.
 *
 * <p>Node'daki iki yapı birebir korunuyor: {@code connections} (deviceId → bağlantı) ve
 * {@code appIndex} (appId → deviceId kümesi). {@code appIndex} olmadan bir app'in bağlı
 * cihazlarını bulmak tüm haritayı taramayı gerektirirdi.
 */
@Component
public class SdkConnectionManager {

    private static final Logger log = LoggerFactory.getLogger(SdkConnectionManager.class);

    public record SdkConnection(
            WebSocketSession session,
            String appId,
            String deviceId,
            String sessionId,
            String apiKey,
            String platform,
            Instant connectedAt
    ) {
    }

    private final Map<String, SdkConnection> connections = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> appIndex = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;

    public SdkConnectionManager(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Aynı cihaz için önceki bağlantı varsa düşürülür (Node: {@code unregister} önce çağrılıyor). */
    public void register(String deviceId, SdkConnection connection) {
        unregister(deviceId);
        connections.put(deviceId, connection);
        appIndex.computeIfAbsent(connection.appId(), k -> ConcurrentHashMap.newKeySet()).add(deviceId);
        log.info("SDK connected — device={} app={}", deviceId, connection.appId());
    }

    public void unregister(String deviceId) {
        SdkConnection connection = connections.remove(deviceId);
        if (connection == null) {
            return;
        }
        Set<String> devices = appIndex.get(connection.appId());
        if (devices != null) {
            devices.remove(deviceId);
        }
        log.info("SDK disconnected — device={} app={}", deviceId, connection.appId());
    }

    public SdkConnection get(String deviceId) {
        return connections.get(deviceId);
    }

    public SdkConnection findBySession(WebSocketSession session) {
        return connections.values().stream()
                .filter(c -> c.session().getId().equals(session.getId()))
                .findFirst()
                .orElse(null);
    }

    public List<String> connectedDeviceIds(String appId) {
        return new ArrayList<>(appIndex.getOrDefault(appId, Collections.emptySet()));
    }

    /** Tek cihaza mesaj. Bağlantı yoksa ya da kapalıysa {@code false} döner — çağıran pending'e alır. */
    public boolean sendTo(String deviceId, Object message) {
        SdkConnection connection = connections.get(deviceId);
        if (connection == null || !connection.session().isOpen()) {
            return false;
        }
        return write(connection, message);
    }

    /** Node: {@code broadcastToApp} — opsiyonel platform filtresiyle. */
    public int broadcastToApp(String appId, Object message, String platform) {
        int sent = 0;
        for (String deviceId : connectedDeviceIds(appId)) {
            SdkConnection connection = connections.get(deviceId);
            if (connection == null || !connection.session().isOpen()) {
                continue;
            }
            if (platform != null && !platform.equals(connection.platform())) {
                continue;
            }
            if (write(connection, message)) {
                sent++;
            }
        }
        return sent;
    }

    public int sendToDevices(List<String> deviceIds, Object message) {
        int sent = 0;
        for (String deviceId : deviceIds) {
            if (sendTo(deviceId, message)) {
                sent++;
            }
        }
        return sent;
    }

    /** Heartbeat taraması için — tüm bağlı cihazların anlık kopyası. */
    public List<String> allDeviceIds() {
        return new ArrayList<>(connections.keySet());
    }

    public Map<String, Integer> stats() {
        return Map.of("totalConnections", connections.size(), "connectedApps", appIndex.size());
    }

    private boolean write(SdkConnection connection, Object message) {
        try {
            String payload = message instanceof String s ? s : objectMapper.writeValueAsString(message);
            // WebSocketSession thread-safe DEĞİL; aynı oturuma eşzamanlı yazım
            // IllegalStateException üretir. Oturum bazında kilitleniyor.
            synchronized (connection.session()) {
                connection.session().sendMessage(new TextMessage(payload));
            }
            return true;
        } catch (IOException | RuntimeException e) {
            log.warn("WS gönderimi başarısız — device={} ({})", connection.deviceId(), e.getMessage());
            return false;
        }
    }
}
