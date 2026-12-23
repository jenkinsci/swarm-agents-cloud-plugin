package io.jenkins.plugins.swarmcloud.api;

import com.github.dockerjava.api.model.Version;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the plugin's Docker HTTP transport against a real HTTP endpoint, exercising the
 * same path that failed with NoSuchMethodError when Apache HttpClient 5.7 was installed.
 */
class DockerSwarmClientTransportTest {

    @Test
    void executesDockerApiRequestOverHttp() throws Exception {
        AtomicReference<String> requestPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            byte[] body = ("{\"Version\":\"27.0.0\",\"ApiVersion\":\"1.44\","
                    + "\"MinAPIVersion\":\"1.12\",\"Os\":\"linux\",\"Arch\":\"amd64\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try (DockerSwarmClient client = new DockerSwarmClient(
                "tcp://127.0.0.1:" + server.getAddress().getPort(), null)) {
            Version version = client.getDockerClient().versionCmd().exec();

            assertEquals("27.0.0", version.getVersion());
            assertEquals("1.44", version.getApiVersion());
            assertTrue(requestPath.get().endsWith("/version"),
                    "Expected a Docker /version request, got: " + requestPath.get());
        } finally {
            server.stop(0);
        }
    }
}
