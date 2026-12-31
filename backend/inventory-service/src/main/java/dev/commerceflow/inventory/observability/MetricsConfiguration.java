package dev.commerceflow.inventory.observability;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import java.net.InetAddress;
import java.util.Set;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false)
@Profile("observability")
public class MetricsConfiguration {
    public MetricsConfiguration(Environment env) throws Exception {
        if(!InetAddress.getByName(env.getRequiredProperty("management.server.address")).isLoopbackAddress())
            throw new IllegalArgumentException("Diagnostic socket must remain loopback-only");
        int port=env.getRequiredProperty("management.server.port",Integer.class);
        int businessPort=env.getProperty("server.port",Integer.class,8080);
        if(port!=0 && port==businessPort)
            throw new IllegalArgumentException("Separate diagnostic socket required");
    }
    @Bean MeterFilter noBusinessIdentityLabels() {
        return new MeterFilter() {
            @Override public MeterFilterReply accept(Meter.Id id) {
                var forbidden=Set.of("orderid","userid","buyerid","traceid","attemptid","eventid","commandid");
                return id.getTags().stream().anyMatch(t->forbidden.contains(t.getKey().replace("_","").toLowerCase(java.util.Locale.ROOT))
                        || ("uri".equals(t.getKey()) && !t.getValue().equals(route(t.getValue()))))
                        ?MeterFilterReply.DENY:MeterFilterReply.NEUTRAL;
            }
        };
    }
    static String route(String value) {
        if(value==null) return "none";
        return value.split("[?#]",2)[0].replaceFirst("^https?://[^/]+","")
                .replaceAll("(?i)[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}","{id}")
                .replaceAll("(?<=/)[0-9]+(?=/|$)","{id}");
    }
    // Normalize before observations create meter IDs; a post-registration map alone would retain raw-ID cache keys.
    @Bean org.springframework.http.client.observation.ClientRequestObservationConvention boundedClientConvention() {
        return new org.springframework.http.client.observation.DefaultClientRequestObservationConvention() {
            @Override public io.micrometer.common.KeyValues getLowCardinalityKeyValues(
                    org.springframework.http.client.observation.ClientRequestObservationContext context) {
                return super.getLowCardinalityKeyValues(context).and(io.micrometer.common.KeyValue.of("uri",route(context.getUriTemplate())));
            }
        };
    }
    @Bean MeterFilter boundedHttpRoutes() {
        return MeterFilter.maximumAllowableTags("http.","uri",100,MeterFilter.deny());
    }
}
