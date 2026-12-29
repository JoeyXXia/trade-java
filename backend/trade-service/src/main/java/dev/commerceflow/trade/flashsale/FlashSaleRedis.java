package dev.commerceflow.trade.flashsale;

import io.lettuce.core.*;
import io.lettuce.core.protocol.ProtocolVersion;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@Profile("database & flash-sale-admission")
public class FlashSaleRedis {
    private final RedisClient client;
    private final String script;
    private final String rebuildScript;

    public FlashSaleRedis(@Value("${commerceflow.admission.host}") String host,
            @Value("${commerceflow.admission.port}") int port,
            @Value("${commerceflow.admission.password}") String password) throws IOException {
        if (password.isBlank()) throw new IllegalArgumentException("Admission Redis password required");
        script = new ClassPathResource("flashsale/admission.lua").getContentAsString(StandardCharsets.UTF_8);
        rebuildScript = new ClassPathResource("flashsale/rebuild.lua").getContentAsString(StandardCharsets.UTF_8);
        client = RedisClient.create(RedisURI.Builder.redis(host, port).withPassword(password.toCharArray())
                .withTimeout(Duration.ofMillis(500)).build());
        client.setOptions(ClientOptions.builder().autoReconnect(false).protocolVersion(ProtocolVersion.RESP2)
                .requestQueueSize(64).disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(500)).build()).build());
    }

    public record Result(String decision, int remaining) {}
    public static class Unavailable extends RuntimeException {}

    public Result execute(String operation, FlashSaleTypes.Activity activity, String attempt, String buyer) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Admission Redis must run after SQL commit");
        }
        String tag = "cf:flash:{" + activity.id() + "}:";
        try (var connection = client.connect()) {
            List<String> result = connection.sync().eval(script, ScriptOutputType.MULTI,
                    new String[]{tag + "control", tag + activity.epoch() + ":admission"},
                    operation, activity.epoch(), Integer.toString(activity.totalQuantity()),
                    micros(activity.startsAt()), micros(activity.endsAt()), attempt, buyer);
            if (result == null || result.size() != 2) throw new Unavailable();
            return new Result(result.getFirst(), Integer.parseInt(result.get(1)));
        } catch (RedisException | IllegalArgumentException failure) {
            // No automatic retry, compensation, or alternate attempt number on unknown outcomes.
            throw new Unavailable();
        }
    }

    private static String micros(String value) {
        Instant time = Instant.parse(value);
        return Long.toString(Math.addExact(Math.multiplyExact(time.getEpochSecond(), 1000000L), time.getNano() / 1000));
    }

    public Result rebuild(String operation, FlashSaleTypes.Activity activity, FlashSaleRebuildStore.Plan plan) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Rebuild Redis must run after SQL commit");
        String tag="cf:flash:{"+activity.id()+"}:";
        try(var connection=client.connect()) {
            List<String> result=connection.sync().eval(rebuildScript,ScriptOutputType.MULTI,
                    new String[]{tag+"control",tag+plan.epoch()+":admission"},operation,plan.previous(),plan.epoch(),
                    Integer.toString(activity.totalQuantity()),micros(activity.startsAt()),micros(activity.endsAt()),
                    Integer.toString(plan.remaining()));
            if(result==null || result.size()!=2) throw new Unavailable();
            return new Result(result.getFirst(),Integer.parseInt(result.get(1)));
        } catch(RedisException | IllegalArgumentException failure) { throw new Unavailable(); }
    }

    @PreDestroy
    void close() { client.shutdown(); }
}
