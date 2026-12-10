package dev.commerceflow.trade.messaging;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

@Configuration(proxyBeanMethods = false)
@Profile("messaging")
public class MessagingConfiguration {
    @Bean HealthIndicator mqRouteHealthIndicator(RocketMqTransport transport) {
        return () -> {
            try { return transport.routeCount() > 0 ? Health.up().build() : Health.down().build(); }
            catch (Exception failure) { return Health.down().build(); }
        };
    }
    @Bean(initMethod = "start", destroyMethod = "close")
    RocketMqTransport rocketMqTransport(
            @Value("${commerceflow.mq.nameserver}") String nameserver,
            @Value("${commerceflow.mq.topic}") String topic,
            @Value("${commerceflow.mq.producer-group}") String producerGroup) {
        return new RocketMqTransport(nameserver, topic, producerGroup);
    }
}
