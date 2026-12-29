package dev.commerceflow.trade.infrastructure;

import io.lettuce.core.*;
import io.lettuce.core.cluster.SlotHash;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.*;

import static org.assertj.core.api.Assertions.*;

@Testcontainers
class FlashSaleAdmissionClusterIT {
    private static final String PASSWORD = UUID.randomUUID().toString();
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>(TestImages.locked("REDIS_IMAGE", "redis"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", PASSWORD,
                    "--cluster-enabled", "yes", "--cluster-config-file", "/tmp/nodes.conf");

    @Test void realClusterAcceptsSameSlotScriptAndRejectsCrossSlotKeys() throws Exception {
        var args = new ArrayList<>(List.of("redis-cli", "--no-auth-warning", "-a", PASSWORD, "CLUSTER", "ADDSLOTS"));
        for (int slot = 0; slot < 16384; slot++) args.add(Integer.toString(slot));
        assertThat(REDIS.execInContainer(args.toArray(String[]::new)).getStdout()).contains("OK");
        var client = RedisClient.create(RedisURI.Builder.redis(REDIS.getHost(), REDIS.getMappedPort(6379))
                .withPassword(PASSWORD.toCharArray()).withTimeout(Duration.ofSeconds(3)).build());
        try (var connection = client.connect()) {
            var commands = connection.sync();
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!commands.clusterInfo().contains("cluster_state:ok") && System.nanoTime() < deadline) Thread.sleep(100);
            assertThat(commands.clusterInfo()).contains("cluster_state:ok");
            String epoch = UUID.randomUUID().toString();
            String[] keys = {"cf:flash:{9007199254740993}:control", "cf:flash:{9007199254740993}:" + epoch + ":admission"};
            assertThat(SlotHash.getSlot(keys[0])).isEqualTo(SlotHash.getSlot(keys[1]));
            String script = new ClassPathResource("flashsale/admission.lua").getContentAsString(StandardCharsets.UTF_8);
            var time = commands.time();
            long now = Long.parseLong(time.getFirst()) * 1000000L + Long.parseLong(time.get(1));
            String[] config = {epoch, "1", Long.toString(now - 1000000), Long.toString(now + 2000000)};
            List<String> initialized = commands.eval(script, ScriptOutputType.MULTI, keys,
                    "INIT", config[0], config[1], config[2], config[3], "", "");
            assertThat(initialized).containsExactly("READY", "1");
            String attempt = UUID.randomUUID().toString();
            List<String> admitted = commands.eval(script, ScriptOutputType.MULTI, keys,
                    "ADMIT", config[0], config[1], config[2], config[3], attempt, "9007199254740993");
            assertThat(admitted).containsExactly("ADMITTED", "0");
            Thread.sleep(2100);
            List<String> afterEnd = commands.eval(script, ScriptOutputType.MULTI, keys,
                    "ADMIT", config[0], config[1], config[2], config[3], attempt, "9007199254740993");
            assertThat(afterEnd).containsExactly("ADMITTED", "0");
            List<String> ended = commands.eval(script, ScriptOutputType.MULTI, keys,
                    "ADMIT", config[0], config[1], config[2], config[3], UUID.randomUUID().toString(), "9007199254740994");
            assertThat(ended).containsExactly("ENDED", "0");
            List<String> replay = commands.eval(script, ScriptOutputType.MULTI, keys,
                    "ADMIT", config[0], config[1], config[2], Long.toString(now - 1), attempt, "9007199254740993");
            // An edited configuration in the same epoch is refused rather than silently accepted.
            assertThat(replay).containsExactly("UNAVAILABLE", "-1");
            List<String> wrongEpoch = commands.eval(script, ScriptOutputType.MULTI, keys,
                    "ADMIT", UUID.randomUUID().toString(), config[1], config[2], config[3], attempt, "9007199254740993");
            assertThat(wrongEpoch).containsExactly("EPOCH_CHANGED", "-1");
            for(int repeat=0;repeat<2;repeat++) {
                List<String> returned = commands.eval(script, ScriptOutputType.MULTI, keys,
                        "RELEASE", config[0], config[1], config[2], config[3], attempt, "9007199254740993");
                assertThat(returned).containsExactly("RETURNED", "1");
            }
            assertThat(commands.hget(keys[1], "remaining")).isEqualTo("1");
            List<String> sealed = commands.eval(script, ScriptOutputType.MULTI, keys,
                    "ADMIT", config[0], config[1], config[2], config[3], attempt, "9007199254740993");
            assertThat(sealed).containsExactly("RETURNED", "1");
            System.out.println("DAY39 CLUSTER repeatedReturnCredit=1 oldAdmitSealed=true sameSlot=true");
            String nextEpoch=UUID.randomUUID().toString();
            String[] rebuiltKeys={keys[0],"cf:flash:{9007199254740993}:"+nextEpoch+":admission"};
            assertThat(SlotHash.getSlot(rebuiltKeys[0])).isEqualTo(SlotHash.getSlot(rebuiltKeys[1]));
            String rebuild=new ClassPathResource("flashsale/rebuild.lua").getContentAsString(StandardCharsets.UTF_8);
            List<String> installed=commands.eval(rebuild,ScriptOutputType.MULTI,rebuiltKeys,
                    "INSTALL",epoch,nextEpoch,config[1],config[2],config[3],"0");
            assertThat(installed).containsExactly("READY","0");
            List<String> opened=commands.eval(rebuild,ScriptOutputType.MULTI,rebuiltKeys,
                    "OPEN",epoch,nextEpoch,config[1],config[2],config[3],"0");
            assertThat(opened).containsExactly("READY","0");
            List<String> delayed=commands.eval(script,ScriptOutputType.MULTI,keys,
                    "RELEASE",config[0],config[1],config[2],config[3],attempt,"9007199254740993");
            assertThat(delayed).containsExactly("EPOCH_CHANGED","-1");
            assertThat(commands.hget(rebuiltKeys[1],"remaining")).isEqualTo("0");
            System.out.println("DAY40 CLUSTER sameSlotRebuild=true reconciledZeroNotFull=true oldReleaseFenced=true");
            assertThatThrownBy(() -> commands.eval(script, ScriptOutputType.MULTI,
                    new String[]{keys[0], "cf:flash:{other}:admission"}, "LOOKUP", config[0], config[1], config[2], config[3], attempt, "1"))
                    .hasMessageContaining("CROSSSLOT");
            System.out.println("DAY37 CLUSTER singleMasterAllSlots=true sameSlotEval=ADMITTED crossSlot=CROSSSLOT largeBuyerIdExact=true oldEpochRejected=true replayAfterEnd=true");
        } finally { client.shutdown(); }
    }
}
