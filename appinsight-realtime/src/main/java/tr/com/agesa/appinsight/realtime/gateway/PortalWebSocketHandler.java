package tr.com.agesa.appinsight.realtime.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code /portal} uç noktası — web portalinin canlı akışı.
 *
 * <p>Portal {@code {"type":"subscribe","app_id":"…"}} gönderir, {@code {"type":"subscribed",…}}
 * yanıtını alır ve o app'in {@code live_event} yayınlarına abone olur.
 *
 * <p>Bu sözleşme yol haritasının §6.1 listesinde YOKTU — inceleme sırasında eksik olduğu
 * tespit edildi. Korunacak sözleşme üç değil dört (bkz. docs/BACKLOG.md).
 */
@Component
public class PortalWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(PortalWebSocketHandler.class);

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> subscriptions = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;

    public PortalWebSocketHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        sessions.put(session.getId(), session);
        subscriptions.put(session.getId(), ConcurrentHashMap.newKeySet());
    }

    /** Binary çerçeve de kabul edilir — gerekçe {@code SdkWebSocketHandler}'da. */
    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        ByteBuffer payload = message.getPayload();
        byte[] bytes = new byte[payload.remaining()];
        payload.get(bytes);
        route(session, new String(bytes, StandardCharsets.UTF_8));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        route(session, message.getPayload());
    }

    private void route(WebSocketSession session, String payload) {
        try {
            JsonNode msg = objectMapper.readTree(payload);
            if ("subscribe".equals(msg.path("type").asText()) && msg.hasNonNull("app_id")) {
                String appId = msg.path("app_id").asText();
                subscriptions.getOrDefault(session.getId(), Set.of()).add(appId);
                send(session, Map.of("type", "subscribed", "app_id", appId));
            }
        } catch (Exception e) {
            // Node: bozuk mesaj sessizce yok sayılır
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
        subscriptions.remove(session.getId());
    }

    /** Bir app'e abone tüm portal oturumlarına yayın yapar. */
    public int broadcast(String appId, Object message) {
        int sent = 0;
        for (Map.Entry<String, Set<String>> entry : subscriptions.entrySet()) {
            if (!entry.getValue().contains(appId)) {
                continue;
            }
            WebSocketSession session = sessions.get(entry.getKey());
            if (session != null && session.isOpen() && send(session, message)) {
                sent++;
            }
        }
        return sent;
    }

    private boolean send(WebSocketSession session, Object message) {
        try {
            synchronized (session) {
                session.sendMessage(new TextMessage(objectMapper.writeValueAsString(message)));
            }
            return true;
        } catch (Exception e) {
            log.warn("Portal yayını gönderilemedi: {}", e.getMessage());
            return false;
        }
    }
}
