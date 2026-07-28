package com.hhh.url.shorter_url.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Binding for {@code app.auth.*}.
 *
 * <p>Registered via {@code @EnableConfigurationProperties} on
 * {@link com.hhh.url.shorter_url.security.WebSecurityConfig} rather than {@code @Component}, because
 * constructor binding on a record requires it. This deliberately differs from the older setter-based
 * {@link Base62Properties} style.
 */
@ConfigurationProperties(prefix = "app.auth")
public record AuthProperties(
        String issuerUri,
        String jwksUri,
        String clientId,
        Cors cors) {

    public record Cors(List<String> allowedOrigins) {
    }
}
