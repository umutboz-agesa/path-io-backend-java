package tr.com.agesa.appinsight.worker.consumer;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tr.com.agesa.appinsight.common.redis.RedisKeys;
import tr.com.agesa.appinsight.worker.config.WorkerProperties;
import tr.com.agesa.appinsight.worker.service.ActiveAppProvider;
import tr.com.agesa.appinsight.worker.service.FunnelMatchingService;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions;

/**
 * {@code ext_events:{appId}} tüketicisi — {@code funnelMatcher.ts → startGclMatcher} karşılığı.
 *
 * <h2>Neden ayrı bir tüketici</h2>
 * SDK eventleri {@code events:{appId}}, bulut log eventleri {@code ext_events:{appId}} akışında.
 * İkisi ayrı akış, ayrı consumer group ve ayrı eşleştirme yolu; tek döngüde birleştirilemez.
 *
 * <h2>Gruba kuyruktan başlanır ({@code $}), baştan değil</h2>
 * Node grubu {@code $} ile açıyor, grup zaten varsa {@code SETID $} ile kuyruğa atlıyor.
 * Sebep: {@code ext_events} çok yüksek hacimli (bu kurulumda 340 binden fazla mesaj) ve
 * bulut log'u geçmişe dönük işlemenin anlamı yok — yeniden başlatmada birikmiş backlog
 * işlenirse hem saatler sürer hem de çoktan geçmiş olaylar için insight tetiklenir.
 *
 * <h2>Hata olsa bile ACK</h2>
 * Node: {@code 'matchGclEvent error — ACKing to prevent backlog'}. Bozuk tek bir mesaj
 * yüzünden pending listesi büyümesin diye karar bilinçli.
 */
@Component
public class GclStreamConsumer {

    private static final Logger log = LoggerFactory.getLogger(GclStreamConsumer.class);

    private static final long MAX_CLAIM_PER_CONSUMER = 1000L;

    private final StringRedisTemplate redis;
    private final FunnelMatchingService matchingService;
    private final WorkerProperties properties;
    private final ActiveAppProvider appProvider;
    private final AtomicBoolean running = new AtomicBoolean(true);

    private Thread worker;
    private List<String> appIds = List.of();

    public GclStreamConsumer(StringRedisTemplate redis,
                             FunnelMatchingService matchingService,
                             WorkerProperties properties,
                             ActiveAppProvider appProvider) {
        this.redis = redis;
        this.matchingService = matchingService;
        this.properties = properties;
        this.appProvider = appProvider;
    }

    /** SDK tüketicisi ({@link EventStreamConsumer}) app listesini çözdükten sonra çalışsın. */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        appIds = appProvider.appIds();
        if (appIds.isEmpty()) {
            log.warn("GCL tüketicisi başlatılmadı — etkin app yok");
            return;
        }

        appIds.forEach(this::ensureGroup);

        log.info("GCL consumer başlıyor — group={} consumer={} dryRun={} appIds={}",
                properties.gclConsumerGroup(), properties.gclConsumerName(), properties.dryRun(), appIds);

        worker = new Thread(this::loop, "gcl-stream-consumer");
        worker.setDaemon(true);
        worker.start();
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (worker != null) {
            worker.interrupt();
        }
    }

    private void ensureGroup(String appId) {
        String key = RedisKeys.extEvents(appId);
        String group = properties.gclConsumerGroup();
        try {
            // '$' = kuyruk. MKSTREAM karşılığı: akış yoksa Spring createGroup zaten oluşturur.
            redis.opsForStream().createGroup(key, ReadOffset.from("$"), group);
            log.info("GCL consumer group oluşturuldu: {} / {}", key, group);
        } catch (Exception e) {
            // BUSYGROUP — grup var. Node gibi kuyruğa atla ki eski backlog işlenmesin.
            try {
                redis.opsForStream().createGroup(key, ReadOffset.from("$"), group);
            } catch (Exception ignored) {
                // zaten var
            }
            setGroupIdToTail(key, group);
        }
        cleanupStaleConsumers(key);
    }

    /** Node: {@code xgroup SETID key group '$'}. Spring'de doğrudan karşılığı yok. */
    private void setGroupIdToTail(String key, String group) {
        try {
            redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) conn ->
                    conn.execute("XGROUP", "SETID".getBytes(), key.getBytes(), group.getBytes(), "$".getBytes()));
        } catch (Exception e) {
            log.warn("GCL grubu kuyruğa alınamadı ({}): {} — backlog işlenebilir", key, e.getMessage());
        }
    }

    /** Ölü tüketicilerden pending devral ve kaydı sil (SDK tüketicisiyle aynı mantık). */
    private void cleanupStaleConsumers(String key) {
        try {
            var consumers = redis.opsForStream().consumers(key, properties.gclConsumerGroup());
            if (consumers == null) {
                return;
            }
            for (var consumer : consumers) {
                String name = consumer.consumerName();
                if (properties.gclConsumerName().equals(name)) {
                    continue;
                }
                PendingMessages pending = redis.opsForStream()
                        .pending(key, Consumer.from(properties.gclConsumerGroup(), name),
                                Range.unbounded(), MAX_CLAIM_PER_CONSUMER);
                if (pending != null && !pending.isEmpty()) {
                    RecordId[] ids = pending.stream().map(PendingMessage::getId).toArray(RecordId[]::new);
                    redis.opsForStream().claim(key, properties.gclConsumerGroup(), properties.gclConsumerName(),
                            XClaimOptions.minIdleMs(1L).ids(ids));
                }
                redis.opsForStream().deleteConsumer(key, Consumer.from(properties.gclConsumerGroup(), name));
                log.info("GCL zombie tüketici silindi: {} / {}", key, name);
            }
        } catch (Exception e) {
            log.warn("GCL zombie temizliği başarısız (kritik değil): {}", e.getMessage());
        }
    }

    private void loop() {
        List<StreamOffset<String>> offsets = appIds.stream()
                .map(appId -> StreamOffset.create(RedisKeys.extEvents(appId), ReadOffset.lastConsumed()))
                .toList();

        // Node: COUNT 100, BLOCK 200
        StreamReadOptions options = StreamReadOptions.empty().count(100).block(Duration.ofMillis(200));
        Consumer consumer = Consumer.from(properties.gclConsumerGroup(), properties.gclConsumerName());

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
                log.error("GCL consumer döngü hatası", e);
                sleepQuietly();
            }
        }
    }

    private void handle(MapRecord<String, Object, Object> record) {
        String key = record.getStream();
        String appId = key == null ? null : key.substring("ext_events:".length());
        try {
            if (appId != null) {
                matchingService.matchGclEvent(UUID.fromString(appId), toEvent(record.getValue()));
            }
        } catch (Exception e) {
            // Node ile aynı: hata olsa da ACK'le, pending listesi büyümesin.
            log.error("matchGclEvent hatası — msg={}: {}", record.getId(), e.getMessage());
        } finally {
            try {
                redis.opsForStream().acknowledge(key, properties.gclConsumerGroup(), record.getId());
            } catch (Exception e) {
                log.warn("GCL ACK başarısız: {}", e.getMessage());
            }
        }
    }

    private static Map<String, String> toEvent(Map<Object, Object> fields) {
        Map<String, String> event = new LinkedHashMap<>();
        fields.forEach((k, v) -> event.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
        return event;
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
