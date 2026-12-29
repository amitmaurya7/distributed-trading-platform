package com.dtp.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@EnableConfigurationProperties(EdgeSettings.class)
public class GatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }

    @Bean
    HttpClientCustomizer singleAttempt() {
        return client -> client.disableRetry(true).followRedirect(false);
    }

    @Bean
    RouteLocator publicRoutes(RouteLocatorBuilder routes, EdgeSettings settings) {
        var builder = routes.routes();
        settings.targets().forEach((name, origin) -> builder.route(name, spec -> spec
                .predicate(exchange -> name.equals(exchange.getAttribute(PublicRoutes.TARGET)))
                .uri(origin)));
        return builder.build();
    }
}
