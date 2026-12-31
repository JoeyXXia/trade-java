package dev.commerceflow.trade.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.*;
import org.testcontainers.images.builder.Transferable;

/** Real collector/dashboard verification, shared only by the Day43 test. No production fixture services. */
final class MonitoringProbe {
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    static void verify(int tradePort,Path inventoryLog,ObjectMapper json) throws Exception {
        Path root=TestImages.repositoryRoot(), module=root.resolve("backend/payment-simulator");
        Path log=module.resolve("target/day43-provider-observability.log");
        String executable=System.getProperty("os.name").startsWith("Windows")?"java.exe":"java";
        Process provider=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin",executable).toString(),"-jar",
                module.resolve("target/payment-simulator-0.1.0-SNAPSHOT.jar").toString(),"--spring.profiles.active=observability",
                "--server.port=0","--management.server.port=0").redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            int providerPort=managementPort(log,provider), inventoryPort=managementPort(inventoryLog,null);
            boolean desktop=System.getProperty("os.name").startsWith("Windows");
            String host=desktop?"host.docker.internal":"host.testcontainers.internal";
            if(!desktop) Testcontainers.exposeHostPorts(tradePort,inventoryPort,providerPort);
            String config="global:\n  scrape_interval: 1s\n  scrape_timeout: 1s\nscrape_configs:\n  - job_name: commerceflow\n    metrics_path: /actuator/prometheus\n    static_configs:\n      - targets: ['"+host+":"+tradePort+"','"+host+":"+inventoryPort+"','"+host+":"+providerPort+"']\n";
            String password=UUID.randomUUID().toString();
            try(Network network=Network.newNetwork();
                var prometheus=new GenericContainer<>(TestImages.locked("PROMETHEUS_IMAGE","prom/prometheus"))
                        .withNetwork(network).withNetworkAliases("prometheus").withAccessToHost(!desktop)
                        .withExposedPorts(9090).withCopyToContainer(Transferable.of(config),"/etc/prometheus/prometheus.yml")
                        .waitingFor(Wait.forHttp("/-/ready").forPort(9090));
                var grafana=new GenericContainer<>(TestImages.locked("GRAFANA_IMAGE","grafana/grafana"))
                        .withNetwork(network).withExposedPorts(3000)
                        .withEnv("GF_SECURITY_ADMIN_PASSWORD",password)
                        .withEnv("GF_AUTH_ANONYMOUS_ENABLED","false").withEnv("GF_ANALYTICS_REPORTING_ENABLED","false")
                        .withCopyFileToContainer(MountableFile.forHostPath(root.resolve("deploy/observability/grafana/provisioning")),"/etc/grafana/provisioning")
                        .withCopyFileToContainer(MountableFile.forHostPath(root.resolve("deploy/observability/grafana/dashboards")),"/var/lib/grafana/dashboards")
                        .waitingFor(Wait.forHttp("/api/health").forPort(3000))) {
                bindLoopback(prometheus,9090);bindLoopback(grafana,3000);
                prometheus.start();grafana.start();
                String base="http://127.0.0.1:"+prometheus.getMappedPort(9090);
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(35);boolean allUp=false;
                while(System.nanoTime()<deadline) {
                    var results=json.readTree(get(base+"/api/v1/query?query=up",null)).path("data").path("result");
                    if(results.size()==3 && java.util.stream.StreamSupport.stream(results.spliterator(),false)
                            .allMatch(n->"1".equals(n.path("value").path(1).asText()))) {allUp=true;break;}
                    Thread.sleep(300);
                }
                assertThat(allUp).as("real Prometheus scrapes all three loopback diagnostic sockets").isTrue();
                var metrics=json.readTree(get(base+"/api/v1/query?query=commerceflow_backlog",null)).path("data").path("result");
                assertThat(metrics.size()).isEqualTo(6);
                String credential="Basic "+Base64.getEncoder().encodeToString(("admin:"+password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                String grafanaBase="http://127.0.0.1:"+grafana.getMappedPort(3000);
                assertThat(json.readTree(get(grafanaBase+"/api/dashboards/uid/commerceflow-day43",credential)).path("dashboard").path("panels").size()).isEqualTo(8);
                var dashboard=json.readTree(Files.readString(root.resolve("deploy/observability/grafana/dashboards/commerceflow.json")));
                for(var panel:dashboard.path("panels")) {
                    String expr=panel.path("targets").path(0).path("expr").asText();
                    assertThat(json.readTree(get(base+"/api/v1/query?query="+java.net.URLEncoder.encode(expr,java.nio.charset.StandardCharsets.UTF_8),null))
                            .path("status").asText()).isEqualTo("success");
                }
                assertThat(json.readTree(get(grafanaBase+"/api/datasources/uid/commerceflow-prom/health",credential)).path("status").asText()).isEqualTo("OK");
                assertThat(get(grafanaBase+"/api/datasources/proxy/uid/commerceflow-prom/api/v1/query?query=commerceflow_backlog",credential)).contains("notification_dead");
                assertThat(prometheus.getContainerInfo().getNetworkSettings().getPorts().getBindings().values().iterator().next()[0].getHostIp()).isEqualTo("127.0.0.1");
                System.out.println("DAY43 MONITORING realPrometheus=true targetsUp=3 durableQueueSeries=6 realGrafana=true provisionedPanels=8 datasourceQuery=true publishedLoopbackOnly=true collectorHost="+host);
            }
        } finally { provider.destroy();if(!provider.waitFor(10,TimeUnit.SECONDS))provider.destroyForcibly(); }
    }
    private static void bindLoopback(GenericContainer<?> container,int port) {
        container.withCreateContainerCmdModifier(command->command.getHostConfig().withPortBindings(
                new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1",0),ExposedPort.tcp(port))));
    }
    private static int managementPort(Path log,Process process) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);
        while(System.nanoTime()<deadline && (process==null||process.isAlive())) {
            if(Files.exists(log)) {
                var matches=Pattern.compile("Tomcat started on port (\\d+)").matcher(Files.readString(log));
                if(matches.find() && matches.find())return Integer.parseInt(matches.group(1));
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("Separate management socket not started; see "+log.getFileName());
    }
    private static String get(String url,String credential) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
        if(credential!=null)request.header("Authorization",credential);
        var result=HTTP.send(request.build(),HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).as("HTTP endpoint %s",url).isEqualTo(200);return result.body();
    }
}
