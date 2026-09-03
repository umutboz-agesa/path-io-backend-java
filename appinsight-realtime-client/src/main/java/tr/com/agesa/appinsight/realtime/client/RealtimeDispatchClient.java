package tr.com.agesa.appinsight.realtime.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * funnel-worker → realtime dispatch çağrısı.
 *
 * <h2>Yol haritası §3.4 kararı</h2>
 * Bağlantı haritası realtime servisinde in-memory. Worker funnel'ı tamamladığında push'un o
 * servise ulaşması gerekiyor. İki seçenek vardı:
 * <ul>
 *   <li><b>Feign + tek replika</b> (şu anki): basit, doğrulanabilir. Realtime birden fazla
 *       replikaya çıkarsa çağrı yanlış replikaya düşebilir — bu yüzden replika sayısı 1.</li>
 *   <li><b>Redis Pub/Sub fan-out</b> (sonraki): tüm replikalar kanalı dinler, bağlantıya sahip
 *       olan push'u yapar. Ölçeklemede doğru olan bu; parite kanıtlandıktan sonra geçilecek.</li>
 * </ul>
 * Yol haritası bilinçli olarak önce basit olanı öneriyor: doğrulanmamış bir motoru
 * doğrulanmamış bir dağıtım katmanıyla birlikte test etmemek için.
 */
@FeignClient(name = "appinsight-realtime", url = "${appinsight.realtime.url}")
public interface RealtimeDispatchClient {

    /** Funnel tamamlandı — bağlı insight'ları değerlendir ve cihaza gönder. */
    @PostMapping("/internal/dispatch")
    DispatchResult dispatch(@RequestBody TriggerContextDto ctx);

    /** Funnel restart sonrası bağlı cihazlara SDK opt-out temizleme mesajı gönderir. */
    @PostMapping("/internal/force-clear-optout")
    NotifyResult forceClearOptout(@RequestBody ForceClearOptoutRequest request);

    /** Operatörün elle insight gönderimi. */
    @PostMapping("/internal/send-manual")
    SendResult sendManual(@RequestBody SendManualRequest request);

    /** Insight kaydetmeden anlık data push. */
    @PostMapping("/internal/data-push")
    SendResult dataPush(@RequestBody DataPushRequest request);

    record DispatchResult(int evaluated, int pushed) {
    }

    record NotifyResult(int notified) {
    }

    record SendResult(int sent, int failed) {
    }

    record ForceClearOptoutRequest(String appId, java.util.List<String> insightIds) {
    }

    record SendManualRequest(String appId, String insightId, java.util.Map<String, Object> target) {
    }

    record DataPushRequest(String appId, String event,
                           java.util.Map<String, Object> data,
                           java.util.Map<String, Object> target) {
    }
}
