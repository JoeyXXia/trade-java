package dev.commerceflow.trade.observability;

import static org.assertj.core.api.Assertions.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class MetricsConfigurationTest {
    private MockEnvironment env() {
        return new MockEnvironment().withProperty("management.server.address","127.0.0.1")
                .withProperty("management.server.port","18080").withProperty("server.port","8080");
    }
    @Test void refusesNonLoopbackAndSharedDiagnosticSocket() {
        assertThatThrownBy(()->new MetricsConfiguration(env().withProperty("management.server.address","0.0.0.0")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("loopback");
        assertThatThrownBy(()->new MetricsConfiguration(env().withProperty("management.server.port","8080")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Separate");
        assertThatThrownBy(()->new MetricsConfiguration(env().withProperty("management.server.port","08080")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Separate");
    }
    @Test void identityTagsCannotCreateSeriesWhileJvmPoolLabelsRemainUsable() throws Exception {
        var config=new MetricsConfiguration(env());
        var registry=new SimpleMeterRegistry();
        try {
            registry.config().meterFilter(config.noBusinessIdentityLabels());
            for(String key:java.util.List.of("orderId","user_id","traceId","attemptId","eventId","commandId"))
                registry.counter("unsafe",key,"per-request-value").increment();
            assertThat(registry.getMeters()).isEmpty();
            registry.counter("safe","pool","HikariPool-1").increment();
            assertThat(registry.get("safe").counter().count()).isEqualTo(1);
        } finally { registry.close(); }
    }
    @Test void capsHttpRouteSeriesAndSanitizesUntrustedTraceText() throws Exception {
        var config=new MetricsConfiguration(env());
        var registry=new SimpleMeterRegistry();
        try {
            registry.config().meterFilter(config.boundedHttpRoutes());
            for(int i=0;i<102;i++)registry.counter("http.server.requests","uri","/fixture/"+i).increment();
            assertThat(registry.find("http.server.requests").meters()).hasSize(100);
        } finally { registry.close(); }
        String canonical=java.util.UUID.randomUUID().toString();
        assertThat(dev.commerceflow.trade.identity.TraceIds.safe(canonical)).isEqualTo(canonical);
        String safe=dev.commerceflow.trade.identity.TraceIds.safe("untrusted\r\ntrace=forged");
        assertThat(java.util.UUID.fromString(safe).toString()).isEqualTo(safe);
    }
}
