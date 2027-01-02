package io.tieringkv.agentmemory.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 端到端 Red/Green 故障注入：真实子进程启动 {@code io.tieringkv.Main} + {@code AgentMemoryExtension}，
 * 写入语义/工作/情景/删除/短 TTL 记忆后执行 {@code destroyForcibly() (kill -9)}，重启校验 WAL 恢复、
 * exact recall@10 = 1.0 且已删/过期零复活。
 */
class AgentMemoryKill9RecoveryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void kill9RecoveryRestoresAckedRecordsExactRecallAndPreventsResurrection(@TempDir Path dir) throws Exception {
        String token = "kill9-synthetic-token-t00";
        Path tokensFile = dir.resolve("tokens.json");
        Files.writeString(tokensFile, "{\"t00\":\"" + token + "\"}", StandardCharsets.UTF_8);

        Path dataDir = dir.resolve("data");
        Path configYaml = dir.resolve("app.yaml");
        Files.writeString(configYaml, """
                server:
                  host: 127.0.0.1
                  port: 0
                  password: "kill9-resp-admin-password"
                wal:
                  fsync-policy: ALWAYS
                  shards: 2
                storage:
                  data-dir: %s
                observability:
                  management-port: 0
                """.formatted(dataDir.toString().replace("\\", "/")), StandardCharsets.UTF_8);

        Path portFile1 = dir.resolve("am1.port");
        Process proc1 = startServerProcess(configYaml, tokensFile, portFile1, dir.resolve("proc1.log"));
        try {
            int port1 = awaitPortFile(portFile1, proc1, 20_000L);
            String base1 = "http://127.0.0.1:" + port1;
            awaitHealthz(base1, 10_000L);

            // 写 10 条持久化语义记录
            for (int i = 0; i < 10; i++) {
                double angle = i * 0.15;
                String body = """
                        {"id":"k-%02d","agent_id":"agent-00","session_id":"s01","kind":"semantic",
                         "text":"persisted doc %d","embedding":[%.6f,%.6f,0.0],
                         "metadata":{"tags":"keep"},"importance":0.5}
                        """.formatted(i, i, Math.cos(angle), Math.sin(angle));
                assertThat(send("POST", base1 + "/v1/memory/records", token, body).statusCode()).isEqualTo(201);
            }
            // 写 1 条随后显式删除（重启后绝不复活）
            assertThat(send("POST", base1 + "/v1/memory/records", token,
                    "{\"id\":\"del-1\",\"agent_id\":\"agent-00\",\"kind\":\"semantic\",\"text\":\"deleted\",\"embedding\":[1.0,0.0,0.0]}")
                    .statusCode()).isEqualTo(201);
            assertThat(send("DELETE", base1 + "/v1/memory/records/del-1?agent_id=agent-00", token, null).statusCode())
                    .isEqualTo(200);
            // 写 1 条极短 TTL（200ms），重启后必已过期不复活
            assertThat(send("POST", base1 + "/v1/memory/records", token,
                    "{\"id\":\"ttl-1\",\"agent_id\":\"agent-00\",\"kind\":\"working\",\"text\":\"ephemeral\",\"embedding\":[1.0,0.0,0.0],\"ttl_ms\":200}")
                    .statusCode()).isEqualTo(201);
            // 写 2 条情景事件
            assertThat(send("POST", base1 + "/v1/memory/sessions/s01/events", token,
                    "{\"agent_id\":\"agent-00\",\"event\":{\"step\":1}}").statusCode()).isEqualTo(201);
            assertThat(send("POST", base1 + "/v1/memory/sessions/s01/events", token,
                    "{\"agent_id\":\"agent-00\",\"event\":{\"step\":2}}").statusCode()).isEqualTo(201);

            // 强杀（等价 kill -9）
            proc1.destroyForcibly();
            assertThat(proc1.waitFor(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            if (proc1.isAlive()) {
                proc1.destroyForcibly();
            }
        }

        // 等待短 TTL 彻底过期后再重启
        Thread.sleep(400L);

        Path portFile2 = dir.resolve("am2.port");
        Process proc2 = startServerProcess(configYaml, tokensFile, portFile2, dir.resolve("proc2.log"));
        try {
            int port2 = awaitPortFile(portFile2, proc2, 20_000L);
            String base2 = "http://127.0.0.1:" + port2;
            awaitHealthz(base2, 10_000L);

            // t_verify: stats 精确返回 10 条存活记录（del-1 与 ttl-1 不计入）
            HttpResponse<String> statsResp = send("GET", base2 + "/v1/memory/stats", token, null);
            assertThat(statsResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(statsResp.body()).get("records").asLong()).isEqualTo(10L);

            // 已删与过期记录绝不复活
            assertThat(send("GET", base2 + "/v1/memory/records/del-1?agent_id=agent-00", token, null).statusCode())
                    .isEqualTo(404);
            assertThat(send("GET", base2 + "/v1/memory/records/ttl-1?agent_id=agent-00", token, null).statusCode())
                    .isEqualTo(404);

            // first_search: exact top-10 与真值 100% 一致（k-00..k-09 按余弦升角有序）
            HttpResponse<String> searchResp = send("POST", base2 + "/v1/memory/search", token,
                    "{\"agent_id\":\"agent-00\",\"query_embedding\":[1.0,0.0,0.0],\"top_k\":10}");
            assertThat(searchResp.statusCode()).isEqualTo(200);
            JsonNode items = MAPPER.readTree(searchResp.body()).get("items");
            assertThat(items.size()).isEqualTo(10);
            assertThat(items.get(0).get("id").asText()).isEqualTo("k-00");
            assertThat(items.get(9).get("id").asText()).isEqualTo("k-09");

            // Episodic 事件完整恢复
            HttpResponse<String> evResp = send("GET", base2 + "/v1/memory/sessions/s01/events?agent_id=agent-00", token, null);
            assertThat(evResp.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(evResp.body()).get("items").size()).isEqualTo(2);
        } finally {
            proc2.destroy();
            if (!proc2.waitFor(5, TimeUnit.SECONDS)) {
                proc2.destroyForcibly();
            }
        }
    }

    private static Process startServerProcess(Path configYaml, Path tokensFile, Path portFile, Path logFile) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        List<String> cmd = List.of(
                javaBin,
                "-Xmx512m",
                "--enable-native-access=ALL-UNNAMED",
                "--sun-misc-unsafe-memory-access=allow",
                "-cp", cp,
                "io.tieringkv.Main",
                "--config", configYaml.toString(),
                "--agent-memory.enabled=true",
                "--agent-memory.host=127.0.0.1",
                "--agent-memory.port=0",
                "--agent-memory.port-file=" + portFile,
                "--agent-memory.tokens-file=" + tokensFile);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());
        return pb.start();
    }

    private static int awaitPortFile(Path portFile, Process proc, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(portFile)) {
                String content = Files.readString(portFile, StandardCharsets.US_ASCII).trim();
                if (!content.isEmpty()) {
                    return Integer.parseInt(content);
                }
            }
            if (!proc.isAlive()) {
                throw new IllegalStateException("server process exited early with code " + proc.exitValue());
            }
            Thread.sleep(25L);
        }
        throw new IllegalStateException("timed out waiting for port file " + portFile);
    }

    private static void awaitHealthz(String baseUrl, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> r = send("GET", baseUrl + "/v1/healthz", null, null);
                if (r.statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
                // retry
            }
            Thread.sleep(25L);
        }
        throw new IllegalStateException("timed out waiting for /v1/healthz");
    }

    private static HttpResponse<String> send(String method, String url, String token, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            b.header("Content-Type", "application/json; charset=utf-8");
            b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
