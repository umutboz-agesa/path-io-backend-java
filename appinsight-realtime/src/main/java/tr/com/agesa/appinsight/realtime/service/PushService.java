package tr.com.agesa.appinsight.realtime.service;

import org.springframework.stereotype.Service;
import tr.com.agesa.appinsight.realtime.gateway.SdkConnectionManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code services/pushService.ts} karşılığı — insight kaydetmeden anlık {@code data_push}.
 *
 * <p><b>Node'un {@code sent} sayımı tuhaf, birebir korunuyor:</b> yalnız {@code all} hedefinde
 * gerçek bağlı cihaz sayısı dönüyor. {@code platform} her zaman 1, {@code device} her zaman 1,
 * {@code devices} ise gönderim başarısına bakmadan listenin uzunluğu. Yani sayı "kaç cihaza
 * ulaştı" değil; portal bunu bilgi amaçlı gösteriyor.
 */
@Service
public class PushService {

    private final SdkConnectionManager connectionManager;

    public PushService(SdkConnectionManager connectionManager) {
        this.connectionManager = connectionManager;
    }

    public int sendDataPush(String appId, String event, Map<String, Object> data, Map<String, Object> target) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "data_push");
        message.put("event", event);
        message.put("data", data == null ? Map.of() : data);

        String type = target == null ? "all" : String.valueOf(target.getOrDefault("type", "all"));

        switch (type) {
            case "platform" -> {
                connectionManager.broadcastToApp(appId, message, String.valueOf(target.get("platform")));
                return 1;
            }
            case "device" -> {
                connectionManager.sendToDevices(List.of(String.valueOf(target.get("device_id"))), message);
                return 1;
            }
            case "devices" -> {
                List<String> ids = stringList(target.get("device_ids"));
                connectionManager.sendToDevices(ids, message);
                return ids.size();
            }
            default -> {
                connectionManager.broadcastToApp(appId, message, null);
                return connectionManager.connectedDeviceIds(appId).size();
            }
        }
    }

    /**
     * Funnel restart sonrası bağlı cihazlara {@code force_clear_optout} gönderir — SDK
     * kendi UserDefaults opt-out'unu temizlesin diye. Gönderilmezse insight cihazda
     * kalıcı olarak gizli kalır.
     */
    public int forceClearOptout(String appId, List<String> insightIds) {
        if (insightIds == null || insightIds.isEmpty()) {
            return 0;
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "force_clear_optout");
        message.put("insight_ids", insightIds);

        connectionManager.broadcastToApp(appId, message, null);
        return connectionManager.connectedDeviceIds(appId).size();
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value) {
        return value instanceof List<?> list ? (List<String>) list : List.of();
    }
}
