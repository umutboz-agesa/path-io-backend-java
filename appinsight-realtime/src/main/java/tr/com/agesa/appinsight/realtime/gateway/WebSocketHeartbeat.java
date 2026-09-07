package tr.com.agesa.appinsight.realtime.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code wsServer.ts → startHeartbeat} karşılığı — ölü SDK bağlantılarını temizler.
 *
 * <h2>Neden gerekli</h2>
 * TCP bağlantısı, karşı taraf sessizce kaybolduğunda (uçak modu, ağ değişimi, uygulama
 * öldürülmesi) hemen kapanmaz; soket "açık" görünmeye devam eder. Bu bağlantılar
 * {@link SdkConnectionManager}'da birikir ve iki soruna yol açar:
 * <ul>
 *   <li>{@code connectedDeviceIds} ölü cihazları da sayar → {@code data-push} ve
 *       elle gönderim uçlarının döndüğü {@code sent} değeri ŞİŞER</li>
 *   <li>Push'lar ölü sokete yazılır, sessizce düşer</li>
 * </ul>
 *
 * <h2>Node ile aynı mantık</h2>
 * Her turda önce bir önceki turdan {@code pong} gelmemiş bağlantılar kapatılır, sonra
 * hepsine {@code ping} atılıp bayrak sıfırlanır. Yani bir cihazın düşmesi için <b>iki tur</b>
 * (60 sn) sessiz kalması gerekir — geçici ağ dalgalanmasında bağlantı kopmasın diye.
 */
@Component
public class WebSocketHeartbeat {

    private static final Logger log = LoggerFactory.getLogger(WebSocketHeartbeat.class);

    /** Node: {@code setInterval(..., 30_000)}. */
    static final long INTERVAL_MS = 30_000;

    /** session id → bir önceki turdan beri pong geldi mi. */
    private final Map<String, Boolean> alive = new ConcurrentHashMap<>();
    private final SdkConnectionManager connectionManager;

    public WebSocketHeartbeat(SdkConnectionManager connectionManager) {
        this.connectionManager = connectionManager;
    }

    public void register(WebSocketSession session) {
        alive.put(session.getId(), true);
    }

    public void onPong(WebSocketSession session) {
        alive.put(session.getId(), true);
    }

    public void unregister(WebSocketSession session) {
        alive.remove(session.getId());
    }

    @Scheduled(fixedDelay = INTERVAL_MS)
    public void sweep() {
        for (String deviceId : connectionManager.allDeviceIds()) {
            SdkConnectionManager.SdkConnection conn = connectionManager.get(deviceId);
            if (conn == null) {
                continue;
            }
            WebSocketSession session = conn.session();
            String sessionId = session.getId();

            if (!session.isOpen()) {
                connectionManager.unregister(deviceId);
                alive.remove(sessionId);
                continue;
            }

            if (Boolean.FALSE.equals(alive.get(sessionId))) {
                // Bir turdur pong yok — bağlantı ölü sayılır
                log.info("Heartbeat: yanıtsız bağlantı kapatılıyor — device={}", deviceId);
                closeQuietly(session);
                connectionManager.unregister(deviceId);
                alive.remove(sessionId);
                continue;
            }

            alive.put(sessionId, false);
            try {
                synchronized (session) {
                    session.sendMessage(new PingMessage());
                }
            } catch (Exception e) {
                log.debug("Heartbeat: ping gönderilemedi — device={} ({})", deviceId, e.getMessage());
            }
        }
    }

    private void closeQuietly(WebSocketSession session) {
        try {
            session.close();
        } catch (Exception e) {
            // Zaten kopmuş olabilir — sorun değil
        }
    }
}
