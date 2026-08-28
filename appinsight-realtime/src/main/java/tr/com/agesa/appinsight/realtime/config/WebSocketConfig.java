package tr.com.agesa.appinsight.realtime.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import tr.com.agesa.appinsight.realtime.gateway.PortalWebSocketHandler;
import tr.com.agesa.appinsight.realtime.gateway.SdkWebSocketHandler;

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
        registry.addHandler(sdkHandler, "/sdk").setAllowedOriginPatterns("*");
        registry.addHandler(portalHandler, "/portal").setAllowedOriginPatterns("*");
    }
}
