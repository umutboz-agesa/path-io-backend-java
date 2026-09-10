package tr.com.agesa.appinsight.worker.consumer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamInfo;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tr.com.agesa.appinsight.common.redis.RedisKeys;
import tr.com.agesa.appinsight.worker.config.WorkerProperties;
import tr.com.agesa.appinsight.worker.service.EventIngestService;
import tr.com.agesa.appinsight.worker.service.FunnelMatchingService;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code workers/eventProcessor.ts} karşılığı — {@code events:{appId}} stream'lerini tüketir.
 *
 * <h2>Consumer group ismi neden config'ten geliyor</h2>
 * Node'un tüketicisi {@code worker-main} adıyla çalışıyor. Java aynı isimle başlarsa Redis
 * mesajı <b>ikisinden yalnız birine</b> verir — yani Java, Node'un eventlerini çalar ve canlı
 * sistem bozulur. Paralel dönemde ayrı isim ({@code worker-shadow}) + {@code dry-run} kullanılır;
 * cutover'da {@code worker-main}'e geçilir ve dry-run kapatılır (yol haritası §6.2).
 *
 * <p>Bu yüzden varsayılan yapılandırma <b>gölge moddur</b>: ayrı grup, yazma yok.
 */
@Component
public class EventStreamConsumer {

    private static final Logger log = LoggerFactory.getLogger(EventStreamConsumer.class);

    /** Zombie tüketiciden tek seferde devralınacak azami pending mesaj sayısı. */
    private static final long MAX_CLAIM_PER_CONSUMER = 1000L;

    private final StringRedisTemplate redis;
    private final EventIngestService ingestService;
    private final FunnelMatchingService matchingService;
    private final WorkerProperties properties;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final AtomicBoolean running = new AtomicBoolean(true);

    private Thread worker;

    /** Açılışta çözülen etkin app listesi — yapılandırmadan ya da DB'den. */
    private List<String> appIds = List.of();

    public EventStreamConsumer(StringRedisTemplate redis,
                               EventIngestService ingestService,
                               FunnelMatchingService matchingService,
                               WorkerProperties properties,
                               ObjectMapper objectMapper,
                               JdbcTemplate jdbcTemplate) {
        this.redis = redis;
        this.ingestService = ingestService;
        this.matchingService = matchingService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        appIds = resolveAppIds();

        if (appIds.isEmpty()) {
            log.error("Etkin app bulunamadı — tüketici başlatılmadı. "
                    + "appinsight.worker.app-ids ayarlayın ya da apps tablosunda is_active=true kayıt olsun.");
            return;
        }

        appIds.forEach(this::ensureGroup);

        log.info("Event consumer başlıyor — group={} consumer={} dryRun={} appIds={}",
                properties.consumerGroup(), properties.consumerName(), properties.dryRun(), appIds);

        worker = new Thread(this::loop, "event-stream-consumer");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Dinlenecek app listesi. Yapılandırmada verilmişse o kullanılır; verilmemişse
     * <b>DB'den etkin app'ler keşfedilir</b>.
     *
     * <p>Node de böyle yapıyor ({@code index.ts} → {@code appService.listActive()}), yani bu
     * davranış paritenin parçası. Ayrıca taşınabilirlik için şart: her ortama elle UUID
     * listesi yazmak gerekmiyor, yeni app eklendiğinde yapılandırma güncellenmesi gerekmiyor.
     *
     * <p>Liste açılışta bir kez çözülür — Node'da da öyle. Yeni bir app eklendiğinde
     * worker'ın yeniden başlatılması gerekir.
     */
    private List<String> resolveAppIds() {
        if (!properties.appIds().isEmpty()) {
            return properties.appIds();
        }
        try {
            List<String> discovered = jdbcTemplate.queryForList(
                    "SELECT id FROM apps WHERE is_active = true", String.class);
            log.info("app-ids yapılandırılmamış — DB'den {} etkin app keşfedildi", discovered.size());
            return discovered;
        } catch (Exception e) {
            log.error("Etkin app listesi DB'den okunamadı: {}", e.getMessage());
            return List.of();
        }
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (worker != null) {
            worker.interrupt();
        }
    }

    /** Grup yoksa oluşturur, ardından zombie tüketicileri temizler. */
    private void ensureGroup(String appId) {
        String key = RedisKeys.events(appId);
        try {
            redis.opsForStream().createGroup(key, ReadOffset.from("0"), properties.consumerGroup());
            log.info("Consumer group oluşturuldu: {} / {}", key, properties.consumerGroup());
        } catch (RedisSystemException e) {
            // BUSYGROUP = grup zaten var; beklenen durum, sessiz geçilmeli.
            // Spring sarmalayıcısının kendi mesajı "Error in execution" olduğu için
            // BUSYGROUP metni yalnız KÖK nedende bulunur — üst mesaja bakmak yanıltıcıydı.
            if (!rootMessageContains(e, "BUSYGROUP")) {
                log.warn("Consumer group oluşturulamadı: {} ({})", key, rootMessage(e));
            }
        }
        cleanupStaleConsumers(key);
    }

    /**
     * Gruptaki eski tüketici kayıtlarını temizler ({@code eventProcessor.ts} açılış adımı).
     *
     * <h2>Neden gerekli</h2>
     * Redis, bir tüketici kaydını süreç ölünce SİLMEZ. Ölü tüketicinin üzerinde kalan pending
     * mesajlar kimseye teslim edilmez — sonsuza kadar askıda kalır. Bu yüzden açılışta:
     * <ol>
     *   <li>Başka tüketicilerin pending mesajları bize devredilir (claim)</li>
     *   <li>O tüketici kaydı gruptan silinir</li>
     * </ol>
     *
     * <p>Node'da bu adım, PID bazlı tüketici isimlerinin bıraktığı zombie birikimi yüzünden
     * eklenmişti. İsimler artık sabit ama yeniden başlatmalar arasında hâlâ gerekli.
     *
     * <p>Hata durumunda akış DEVAM eder — temizlik kritik değil, tüketmek kritik.
     */
    private void cleanupStaleConsumers(String key) {
        try {
            StreamInfo.XInfoConsumers consumers =
                    redis.opsForStream().consumers(key, properties.consumerGroup());

            for (StreamInfo.XInfoConsumer consumer : consumers) {
                String name = consumer.consumerName();
                if (properties.consumerName().equals(name)) {
                    continue;
                }

                // Sayı parametresiz pending() çağrısı "Count must not be negative" ile patlıyor —
                // sınır açıkça verilmeli.
                PendingMessages pending = redis.opsForStream()
                        .pending(key, Consumer.from(properties.consumerGroup(), name),
                                Range.unbounded(), MAX_CLAIM_PER_CONSUMER);
                if (pending != null && !pending.isEmpty()) {
                    RecordId[] ids = pending.stream().map(PendingMessage::getId).toArray(RecordId[]::new);
                    redis.opsForStream().claim(key, properties.consumerGroup(), properties.consumerName(),
                            XClaimOptions.minIdleMs(1L).ids(ids));
                    log.info("Zombie tüketiciden {} pending mesaj devralındı: {}", ids.length, name);
                }

                redis.opsForStream().deleteConsumer(key, Consumer.from(properties.consumerGroup(), name));
                log.info("Zombie tüketici silindi: {} / {}", key, name);
            }
        } catch (Exception e) {
            log.warn("Zombie tüketici temizliği başarısız (kritik değil): {}", e.getMessage());
        }
    }

    private static boolean rootMessageContains(Throwable t, String needle) {
        String message = rootMessage(t);
        return message != null && message.contains(needle);
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root.getMessage();
    }

    private void loop() {
        List<StreamOffset<String>> offsets = appIds.stream()
                .map(appId -> StreamOffset.create(RedisKeys.events(appId), ReadOffset.lastConsumed()))
                .toList();

        StreamReadOptions options = StreamReadOptions.empty()
                .count(50)
                .block(Duration.ofMillis(properties.blockMs()));

        Consumer consumer = Consumer.from(properties.consumerGroup(), properties.consumerName());

        while (running.get()) {
            try {
                List<MapRecord<String, Object, Object>> records = redis.opsForStream()
                        .read(consumer, options, offsets.toArray(StreamOffset[]::new));

                if (records == null || records.isEmpty()) {
                    continue;
                }
                for (MapRecord<String, Object, Object> record : records) {
                    handle(record);
                }
            } catch (Exception e) {
                if (!running.get()) {
                    return;
                }
                log.error("Event consumer döngü hatası", e);
                sleep(1000);
            }
        }
    }

    private void handle(MapRecord<String, Object, Object> record) {
        String streamKey = record.getStream();
        String appId = streamKey == null ? null : streamKey.substring(streamKey.indexOf(':') + 1);
        try {
            ingestService.process(toEvent(appId, record.getValue()), properties.dryRun());

            // Funnel eşleştirme. Node'da bu AYRI bir tüketici (funnel-matchers grubu) ama karar
            // mantığı aynı event üzerinde çalışıyor; tek tüketicide birleştirmek gölge modda
            // karar diff'ini kolaylaştırıyor. Cutover'da ayrı gruba bölünecek — docs/BACKLOG.md.
            matchingService.matchScreenEvent(UUID.fromString(appId), stringFields(record.getValue()));

            // Node ile aynı sıra: önce işle, sonra ack. İşlem patlarsa mesaj pending kalır.
            redis.opsForStream().acknowledge(streamKey, properties.consumerGroup(), record.getId());
        } catch (Exception e) {
            log.error("Event işlenemedi: appId={} id={}", appId, record.getId(), e);
        }
    }

    /** Stream alanlarını ham String haritasına çevirir (matcher bu biçimi bekliyor). */
    private static Map<String, String> stringFields(Map<Object, Object> fields) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        fields.forEach((k, v) -> out.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
        return out;
    }

    /** Stream alanları: device_id, session_id, screen, event, ts, duration, platform, props. */
    private EventIngestService.ScreenEvent toEvent(String appId, Map<Object, Object> fields) {
        return new EventIngestService.ScreenEvent(
                UUID.fromString(appId),
                str(fields.get("device_id")),
                emptyToNull(str(fields.get("session_id"))),
                str(fields.get("screen")),
                str(fields.get("event")),
                Instant.ofEpochMilli(Long.parseLong(str(fields.get("ts")))),
                parseDuration(str(fields.get("duration"))),
                emptyToNull(str(fields.get("platform"))),
                parseProps(str(fields.get("props"))));
    }

    /** Node: {@code Number(data.duration) || undefined} — 0 ve NaN ikisi de null olur. */
    private static Integer parseDuration(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            int value = (int) Double.parseDouble(raw);
            return value == 0 ? null : value;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Map<String, Object> parseProps(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(raw, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
