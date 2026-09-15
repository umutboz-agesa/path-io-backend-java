package tr.com.agesa.appinsight.realtime.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;
import tr.com.agesa.appinsight.realtime.gateway.PortalWebSocketHandler;
import tr.com.agesa.appinsight.realtime.gateway.SdkWebSocketHandler;

import java.util.Collections;
import java.util.List;

/**
 * WS uç noktaları — Node ile AYNI yollar: {@code /sdk} ve {@code /portal}.
 *
 * <p><b>Port farkı bilinçli:</b> Node WS'i 3001'de dinliyor ve canlı SDK'lar oraya bağlı.
 * Java varsayılan olarak 3011'de dinler; böylece paralel dönemde gerçek cihaz trafiği
 * çalınmaz. Cutover'da port 3001'e alınır ve Node kapatılır.
 *
 * <p>STOMP kullanılmıyor — SDK ham JSON bekliyor (yol haritası §4).
 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final SdkWebSocketHandler sdkHandler;
    private final PortalWebSocketHandler portalHandler;

    public WebSocketConfig(SdkWebSocketHandler sdkHandler, PortalWebSocketHandler portalHandler) {
        this.sdkHandler = sdkHandler;
        this.portalHandler = portalHandler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(sdkHandler, "/sdk")
                .setAllowedOriginPatterns("*")
                .setHandshakeHandler(noCompressionHandshake());
        registry.addHandler(portalHandler, "/portal")
                .setAllowedOriginPatterns("*")
                .setHandshakeHandler(noCompressionHandshake());
    }

    /**
     * Sıkıştırma eklentisini ({@code permessage-deflate}) REDDEDEN el sıkışma.
     *
     * <h2>Neden gerekli — iOS SDK'yı bağlanamaz hale getiriyordu</h2>
     * iOS {@code URLSessionWebSocketTask} el sıkışmada her zaman
     * {@code Sec-WebSocket-Extensions: permessage-deflate} istiyor. Tomcat bunu KABUL edip
     * yanıtta yankılıyordu; iOS de bundan sonra <b>sıkıştırılmış</b> çerçeve göndermeye
     * başlıyordu. Sonuç: el sıkışma 101 ile başarılı görünüyor, ardından ilk mesaj
     * (<code>sdk_init</code>) sunucuya hiç ulaşmadan bağlantı düşüyordu. SDK tarafında
     * belirti {@code NSPOSIXErrorDomain Code=57 "Socket is not connected"} ve saniyede bir
     * yeniden bağlanma döngüsüydü; sunucu log'unda ise <b>hiçbir iz yoktu</b>, çünkü mesaj
     * işleyiciye hiç gelmiyordu.
     *
     * <h2>Node neden etkilenmiyordu</h2>
     * Node'un {@code ws} kütüphanesinde sunucu tarafı varsayılanı
     * {@code perMessageDeflate: false} ve {@code wsServer.ts} bunu açmıyor — yani Node
     * sıkıştırmayı hiç pazarlık etmiyor, iOS de düz çerçeve gönderiyor. Bu davranışı
     * korumak paritenin parçası.
     *
     * <p>Boş liste döndürmek, isteği reddetmek değil: el sıkışma başarılı olur, yalnız
     * yanıtta {@code Sec-WebSocket-Extensions} başlığı yer almaz — RFC 6455'e göre istemci
     * o zaman sıkıştırma kullanmaz.
     */
    private DefaultHandshakeHandler noCompressionHandshake() {
        return new DefaultHandshakeHandler() {
            @Override
            protected List<WebSocketExtension> filterRequestedExtensions(
                    ServerHttpRequest request,
                    List<WebSocketExtension> requested,
                    List<WebSocketExtension> supported) {
                return Collections.emptyList();
            }
        };
    }
}
