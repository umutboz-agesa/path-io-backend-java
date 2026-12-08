package tr.com.agesa.appinsight.realtime.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import tr.com.agesa.appinsight.common.error.AppException;
import tr.com.agesa.appinsight.realtime.handler.SdkInitHandler;
import tr.com.agesa.appinsight.realtime.handler.SdkMessageHandler;

/**
 * {@code /sdk} uç noktası — SDK bağlantıları.
 *
 * <p><b>STOMP DEĞİL, ham TextWebSocketHandler.</b> iOS SDK düz JSON gönderiyor ve mesajı
 * {@code type} alanına göre ayırıyor; STOMP kendi çerçeve protokolünü ekleyeceği için
 * SDK'nın hiçbir mesajı çözülemezdi (yol haritası §4'ün açık uyarısı).
 */
@Component
public class SdkWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(SdkWebSocketHandler.class);

    private final ObjectMapper objectMapper;
    private final SdkConnectionManager connectionManager;
    private final SdkInitHandler initHandler;
    private final SdkMessageHandler messageHandler;
    private final WebSocketHeartbeat heartbeat;

    public SdkWebSocketHandler(ObjectMapper objectMapper,
                               SdkConnectionManager connectionManager,
                               SdkInitHandler initHandler,
                               SdkMessageHandler messageHandler,
                               WebSocketHeartbeat heartbeat) {
        this.objectMapper = objectMapper;
        this.connectionManager = connectionManager;
        this.initHandler = initHandler;
        this.messageHandler = messageHandler;
        this.heartbeat = heartbeat;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        heartbeat.register(session);
    }

    /** Node: {@code ws.on('pong', ...)} — bağlantının canlı olduğunun tek kanıtı. */
    @Override
    protected void handlePongMessage(WebSocketSession session, PongMessage message) {
        heartbeat.onPong(session);
    }

    /**
     * <b>Binary çerçeveler de kabul edilir</b> — iOS SDK JSON'ı binary olarak gönderiyor.
     *
     * <p>{@code WebSocketManager.swift} mesajı {@code URLSessionWebSocketTask.Message.data(_:)}
     * ile yolluyor, yani WS binary opcode'u (0x2) kullanılıyor. Spring'in
     * {@link TextWebSocketHandler}'ı binary çerçeveyi varsayılan olarak REDDEDİP bağlantıyı
     * {@code NOT_ACCEPTABLE} / "Binary messages not supported" ile kapatıyor — bu yüzden iOS
     * SDK Java'ya hiç bağlanamıyordu: el sıkışma 101 ile başarılı görünüyor, ilk mesaj
     * geldiğinde bağlantı kapanıyor ve SDK saniyede bir yeniden bağlanma döngüsüne giriyordu.
     *
     * <p>Node'da bu sorun yok: {@code ws.on('message', data => ...)} hem string hem Buffer
     * alıyor ve {@code data.toString()} ile ayrıştırıyor — çerçeve tipi hiç sorgulanmıyor.
     * Parite için Java da iki tipi ayırt etmemeli.
     */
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
        JsonNode msg;
        try {
            msg = objectMapper.readTree(payload);
        } catch (Exception e) {
            // Node: {"error":"Invalid JSON"} — bağlantı KAPATILMAZ
            send(session, "{\"error\":\"Invalid JSON\"}");
            return;
        }

        String type = msg.path("type").asText("");
        try {
            switch (type) {
                case "sdk_init" -> initHandler.handle(session, msg);
                case "screen_event" -> messageHandler.handleScreenEvent(session, msg);
                case "insight_action" -> messageHandler.handleInsightAction(msg);
                case "insight_optout" -> messageHandler.handleInsightOptout(msg);
                case "member_register" -> messageHandler.handleMemberRegister(session, msg);
                case "analytics_id" -> messageHandler.handleAnalyticsId(session, msg);
                default -> log.warn("Bilinmeyen WS mesaj tipi: {}", type);
            }
        } catch (Exception e) {
            log.error("WS mesajı işlenemedi — type={}", type, e);
            reportFailure(session, type, e);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        heartbeat.unregister(session);
        SdkConnectionManager.SdkConnection connection = connectionManager.findBySession(session);
        if (connection != null) {
            messageHandler.endSession(connection.sessionId());
            connectionManager.unregister(connection.deviceId());
        }
    }

    /**
     * {@code messageRouter.ts} catch bloğunun karşılığı — hatayı İSTEMCİYE bildirir.
     *
     * <p>{@code sdk_init} özel: Node {@code init_error} gönderip bağlantıyı 1008 ile
     * KAPATIYOR. Kapatılmazsa SDK el sıkışmanın bittiğini anlayamaz; yanıt beklemeye
     * devam eder, yeniden bağlanma döngüsü de tetiklenmez — bağlantı sessizce ölü kalır.
     * Hatanın yalnız sunucu log'una yazılması bu yüzden yeterli değil.
     *
     * <p>Diğer mesaj tiplerinde bağlantı açık kalır, yalnız hata gövdesi gönderilir.
     */
    private void reportFailure(WebSocketSession session, String type, Exception e) {
        String message = e.getMessage() == null ? "Init failed" : e.getMessage();
        int status = e instanceof AppException ae ? ae.getStatusCode() : 500;
        String code = status == 401 ? "UNAUTHORIZED" : "INTERNAL";

        try {
            if ("sdk_init".equals(type)) {
                send(session, objectMapper.writeValueAsString(
                        Map.of("type", "init_error", "code", code, "message", message)));
                session.close(new CloseStatus(1008, message));
            } else {
                send(session, objectMapper.writeValueAsString(
                        Map.of("error", message, "code", code)));
            }
        } catch (Exception ignored) {
            // Bağlantı zaten kopmuş olabilir — ikinci bir hata üretmenin anlamı yok.
        }
    }

    private void send(WebSocketSession session, String payload) {
        try {
            synchronized (session) {
                session.sendMessage(new TextMessage(payload));
            }
        } catch (Exception e) {
            log.warn("WS yanıtı gönderilemedi: {}", e.getMessage());
        }
    }
}
