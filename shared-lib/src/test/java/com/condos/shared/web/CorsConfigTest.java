package com.condos.shared.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.cors.CorsConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S2-02b (SEC-24): orígenes CORS desde APP_CORS_ALLOWED_ORIGINS, sin localhost por defecto. */
class CorsConfigTest {

    private static CorsConfiguration cfg(String raw) {
        var src = new CorsConfig().corsConfigurationSource(raw);
        return ((org.springframework.web.cors.UrlBasedCorsConfigurationSource) src)
                .getCorsConfiguration(new MockHttpServletRequest("GET", "/condos/api/x"));
    }

    @Test
    void defaultIsOnlyProductionHttpsOrigin() {
        assertThat(cfg("").getAllowedOrigins()).containsExactly("https://condosadmin.site");
        assertThat(cfg(null).getAllowedOrigins()).noneMatch(o -> o.contains("localhost") || o.startsWith("http://"));
    }

    @Test
    void readsCommaSeparatedList() {
        assertThat(cfg(" https://condosadmin.site , https://app.condosadmin.site/ ,http://localhost:8081").getAllowedOrigins())
                .containsExactly("https://condosadmin.site", "https://app.condosadmin.site", "http://localhost:8081");
    }

    @Test
    void evilOriginIsNotAllowed() {
        assertThat(cfg("https://condosadmin.site").checkOrigin("https://evil.example")).isNull();
        assertThat(cfg("https://condosadmin.site").checkOrigin("https://condosadmin.site")).isEqualTo("https://condosadmin.site");
    }

    @Test
    void wildcardsAndInvalidOriginsFailStartup() {
        assertThatThrownBy(() -> CorsConfig.parseOrigins("*")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CorsConfig.parseOrigins("https://*.condosadmin.site")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CorsConfig.parseOrigins("condosadmin.site")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> CorsConfig.parseOrigins("https://condosadmin.site/path")).isInstanceOf(IllegalStateException.class);
    }
}
