package edu.classroom.realtime.api;

import jakarta.servlet.ServletContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration(proxyBeanMethods = false)
@EnableWebSocket
public class RealtimeWebSocketConfiguration implements WebSocketConfigurer {
    private final RoomWebSocketHandler handler;
    private final GatewayHandshakeInterceptor handshake;
    private final String[] origins;

    public RealtimeWebSocketConfiguration(RoomWebSocketHandler handler, GatewayHandshakeInterceptor handshake,
                                          @Value("${app.allowed-origins}") String origins) {
        this.handler = handler;
        this.handshake = handshake;
        this.origins = origins.split(",");
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/v1").addInterceptors(handshake).setAllowedOrigins(origins);
    }

    @Bean
    ServletServerContainerFactoryBean websocketContainer(ServletContext context) {
        var container = new ServletServerContainerFactoryBean() {
            @Override
            public void afterPropertiesSet() {
                // MockMvc 没有 Jakarta 容器；真实服务器使用标准初始化。
                if (context.getAttribute("jakarta.websocket.server.ServerContainer") != null) {
                    super.afterPropertiesSet();
                }
            }
        };
        container.setMaxTextMessageBufferSize(RoomWebSocketHandler.MAX_FRAME_BYTES);
        container.setMaxBinaryMessageBufferSize(RoomWebSocketHandler.MAX_FRAME_BYTES);
        container.setAsyncSendTimeout(5000L);
        return container;
    }
}
