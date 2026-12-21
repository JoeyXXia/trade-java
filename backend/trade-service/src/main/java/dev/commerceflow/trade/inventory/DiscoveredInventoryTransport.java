package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import feign.FeignException;
import feign.RetryableException;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.cloud.openfeign.loadbalancer.LoadBalancerFeignRequestTransformer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

@Configuration(proxyBeanMethods = false)
@Profile("database & inventory-saga & inventory-discovery")
@EnableFeignClients(clients = DiscoveredInventoryTransport.Client.class)
class DiscoveredInventoryTransport {
    @FeignClient(name = "inventory-service", path = "/internal/inventory/v1/reservations")
    interface Client {
        @GetMapping("/{orderId}/commands/{commandId}")
        JsonNode lookup(@PathVariable("orderId") String orderId, @PathVariable("commandId") String commandId,
                        @RequestHeader("Authorization") String authorization, @RequestHeader("X-Trace-Id") String traceId);

        @PostMapping(path = "/{orderId}/{action}", consumes = MediaType.APPLICATION_JSON_VALUE)
        JsonNode send(@PathVariable("orderId") String orderId, @PathVariable("action") String action,
                      @RequestHeader("Authorization") String authorization, @RequestHeader("X-Trace-Id") String traceId,
                      @RequestBody String body);
    }

    @Bean
    InventoryCommandTransport inventoryFeignTransport(Client client,
            @Value("${commerceflow.inventory.command-token}") String token) {
        String authorization = InventoryCommandTransport.bearer(token);
        return (command, query) -> {
            String order = Long.toString(command.order());
            try {
                return query
                        ? client.lookup(order, command.id(), authorization, command.traceId())
                        : client.send(order, command.purpose().kind.toLowerCase(java.util.Locale.ROOT),
                                authorization, command.traceId(), command.payload());
            } catch (RetryableException | UntrustedInstance failure) {
                throw new IOException("Inventory instance unavailable", failure);
            } catch (FeignException failure) {
                if (query && failure.status() == 404) {
                    return null;
                }
                if (failure.status() <= 0 || failure.status() == 200) {
                    throw new IOException("Unknown inventory result", failure);
                }
                throw new InventoryCommandTransport.HttpFailure(failure.status());
            }
        };
    }

    @Bean
    LoadBalancerFeignRequestTransformer inventoryLoopbackOnly() {
        return (request, instance) -> {
            if ("inventory-service".equals(instance.getServiceId()) && !"127.0.0.1".equals(instance.getHost())) {
                throw new UntrustedInstance();
            }
            return request;
        };
    }

    private static final class UntrustedInstance extends RuntimeException {}
}
