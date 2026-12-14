package io.tieringkv.runtime;

import io.tieringkv.cluster.rpc.RpcFrame;
import io.tieringkv.cluster.rpc.RpcMessageType;
import io.tieringkv.runtime.CoordinatorRuntime.RuntimeCoordinator;
import io.tieringkv.runtime.GatewayRuntime.RunningGateway;
import io.tieringkv.runtime.MetadataRuntime.RunningMetadata;
import io.tieringkv.runtime.ParticipantRuntime.RunningParticipant;
import io.tieringkv.testkit.TestPorts;
import io.tieringkv.transaction.router.TxnParticipantClient;
import io.tieringkv.transaction.router.TxnTransport;
import io.tieringkv.transaction.rpc.TxnRpcCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 11A（ADR-0399）端到端证伪测试（红线 ①②③ 全覆盖）：
 * <ul>
 *   <li>红线 ③-1：集群模式下 {@code SET k ""} → {@code GET k} 返回空串 {@code byte[0]}（非 nil）且 {@code EXISTS k == 1}，
 *       缺失键返回 {@code null} 且 {@code EXISTS == 0}；</li>
 *   <li>红线 ③-2：非 UTF-8 原始二进制（全 0x00..0xFF、非法 UTF-8 序列、128 KiB 大块及 {@code TypedValueCodec}
 *       复合结构 {@code HSET/HGET}）经真实 TCP {@code Gateway → Coordinator → Participant} 逐字节无损且 {@code GET} 报 WRONGTYPE；</li>
 *   <li>红线 ③-3：{@link RpcMessageType#ERROR} 帧精准拦截，且重试路径使用异步延迟调度绝不阻塞调用线程；</li>
 *   <li>并发高深度流水线同键 {@code SET → GET} 严格 FIFO 线性一致，以及 {@code --gateway-async-get=false} 回退开关优先级。</li>
 * </ul>
 */
class Wave11AGatewayAsyncGetFalsificationTest {

    @TempDir
    Path tempDir;

    @Test
    void binaryValuesEmptyStringsCompoundTypesAndPipelinedFifoAreExactOverRealCluster() throws Exception {
        Path metaDir = tempDir.resolve("meta");
        Path p1Dir = tempDir.resolve("p1");
        Path p2Dir = tempDir.resolve("p2");
        Files.createDirectories(metaDir);
        Files.createDirectories(p1Dir);
        Files.createDirectories(p2Dir);

        int metaPort = TestPorts.freePort();
        int p1Port = TestPorts.freePort();
        int p2Port = TestPorts.freePort();
        int coordPort = TestPorts.freePort();
        int gwPort = TestPorts.freePort();

        try (RunningMetadata meta = MetadataRuntime.startServer(Map.of(
                "node-id", "meta-11a",
                "rpc-port", String.valueOf(metaPort),
                "data-dir", metaDir.toString()));
             RunningParticipant p1 = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p1-11a",
                     "region-id", "r1",
                     "rpc-port", String.valueOf(p1Port),
                     "data-dir", p1Dir.toString()));
             RunningParticipant p2 = ParticipantRuntime.startServer(Map.of(
                     "node-id", "p2-11a",
                     "region-id", "r2",
                     "rpc-port", String.valueOf(p2Port),
                     "data-dir", p2Dir.toString()))) {

            String regionsSpec = "r1@127.0.0.1:" + p1.boundPort()
                    + ",r2@127.0.0.1:" + p2.boundPort();
            RuntimeCoordinator coordinator = RuntimeCoordinator.start(Map.of(
                    "node-id", "gw-11a",
                    "rpc-port", String.valueOf(coordPort),
                    "metadata-node", "127.0.0.1",
                    "metadata-port", String.valueOf(meta.boundPort()),
                    "regions", regionsSpec));

            try (RunningGateway gateway = GatewayRuntime.startServer(coordinator, gwPort, null);
                 RawBinaryRespClient client = new RawBinaryRespClient("127.0.0.1", gateway.port())) {

                // 1. 空字符串 "" 与缺失键 nil 精确区分
                assertThat(client.execSimple("SET", bytes("empty-key"), new byte[0])).isEqualTo("OK");
                byte[] emptyVal = client.execBulk("GET", bytes("empty-key"));
                assertThat(emptyVal).isNotNull().isEmpty();
                assertThat(client.execInt("EXISTS", bytes("empty-key"))).isEqualTo(1L);

                assertThat(client.execBulk("GET", bytes("absent-key-11a"))).isNull();
                assertThat(client.execInt("EXISTS", bytes("absent-key-11a"))).isEqualTo(0L);

                // 2. 全字节值 0x00..0xFF + 非法 UTF-8 序列逐字节无损
                byte[] allBytes = new byte[256];
                for (int i = 0; i < 256; i++) {
                    allBytes[i] = (byte) i;
                }
                assertThat(client.execSimple("SET", bytes("bin:all256"), allBytes)).isEqualTo("OK");
                assertThat(client.execBulk("GET", bytes("bin:all256"))).isEqualTo(allBytes);

                byte[] invalidUtf8 = new byte[]{
                        0x00, (byte) 0x80, (byte) 0xFE, (byte) 0xFF,
                        (byte) 0xC0, (byte) 0xAF, (byte) 0xE4, (byte) 0xB8, 0x01, 0x7F
                };
                assertThat(client.execSimple("SET", bytes("bin:badutf8"), invalidUtf8)).isEqualTo("OK");
                assertThat(client.execBulk("GET", bytes("bin:badutf8"))).isEqualTo(invalidUtf8);

                // 3. 128 KiB 随机二进制大块无损往返
                byte[] largeBin = new byte[128 * 1024];
                for (int i = 0; i < largeBin.length; i++) {
                    largeBin[i] = (byte) ((i * 131 + 17) & 0xFF);
                }
                assertThat(client.execSimple("SET", bytes("bin:128k"), largeBin)).isEqualTo("OK");
                assertThat(client.execBulk("GET", bytes("bin:128k"))).isEqualTo(largeBin);

                // 4. TypedValueCodec 复合类型（HASH 内含二进制长度头）读写无损且 GET 报 WRONGTYPE
                assertThat(client.execInt("HSET", bytes("hash:11a"), bytes("f1"), invalidUtf8)).isEqualTo(1L);
                assertThat(client.execBulk("HGET", bytes("hash:11a"), bytes("f1"))).isEqualTo(invalidUtf8);
                assertThat(client.execError("GET", bytes("hash:11a"))).contains("WRONGTYPE");

                // 5. 多客户端高深度流水线同键 SET -> GET 严格 FIFO 线性一致（覆盖 drainStripe ABA 边界）
                int clients = 16;
                int rounds = 100;
                ExecutorService pool = Executors.newFixedThreadPool(clients);
                try {
                    List<Future<?>> tasks = new ArrayList<>(clients);
                    for (int c = 0; c < clients; c++) {
                        final int cid = c;
                        tasks.add(pool.submit(() -> {
                            try (RawBinaryRespClient pipeClient =
                                         new RawBinaryRespClient("127.0.0.1", gateway.port())) {
                                byte[] key = bytes("fifo:client:" + cid);
                                for (int r = 0; r < rounds; r++) {
                                    byte[] val = new byte[]{(byte) cid, (byte) (r >>> 8), (byte) r, (byte) 0xFF};
                                    pipeClient.sendRaw("SET", key, val);
                                    pipeClient.sendRaw("GET", key);
                                    pipeClient.flush();
                                    assertThat(pipeClient.readSimple()).isEqualTo("OK");
                                    assertThat(pipeClient.readBulk()).isEqualTo(val);
                                }
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        }));
                    }
                    for (Future<?> task : tasks) {
                        task.get(20, TimeUnit.SECONDS);
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
        }
    }

    @Test
    void errorFrameInterceptedAndRetryIsNonBlockingWithoutSleepingCallerThread() throws Exception {
        // 1. RpcMessageType.ERROR 帧必须在解码前精准拦截，绝不误判为 OK 或 null
        RpcFrame errFrame = new RpcFrame(7L, RpcMessageType.ERROR,
                "ERR RATE_LIMIT".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> TxnRpcCodec.decodeRawGetFrame(errFrame))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ERR RATE_LIMIT");

        TxnTransport errorTransport = (target, regionId, type, payload) ->
                CompletableFuture.completedFuture(errFrame);
        TxnParticipantClient errClient = new TxnParticipantClient("n1", "r1", errorTransport);
        assertThatThrownBy(() -> errClient.getRaw(bytes("k")).get(2, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ERR RATE_LIMIT");

        // 2. 重试退避必须走 delayedExecutor 非阻塞调度：当 transport 在回调线程完成失败 Future 时，
        //    completeExceptionally 触发的回调返回耗时远低于 RETRY_DELAY_MILLIS(10ms)，绝不在 EventLoop 上 sleep
        AtomicInteger attempts = new AtomicInteger();
        List<CompletableFuture<RpcFrame>> attemptFutures = new ArrayList<>();
        TxnTransport stagedTransport = (target, regionId, type, payload) -> {
            int n = attempts.incrementAndGet();
            if (n <= 2) {
                CompletableFuture<RpcFrame> f = new CompletableFuture<>();
                synchronized (attemptFutures) {
                    attemptFutures.add(f);
                }
                return f;
            }
            return CompletableFuture.completedFuture(RpcFrame.wrapOwned(
                    n, RpcMessageType.TXN_GET_RESPONSE,
                    TxnRpcCodec.encodeRawGetResponse(bytes("after-retry"))));
        };
        TxnParticipantClient retryClient = new TxnParticipantClient("n1", "r1", stagedTransport);
        CompletableFuture<byte[]> resultFuture = retryClient.getRaw(bytes("retry-k"));

        CompletableFuture<RpcFrame> first;
        synchronized (attemptFutures) {
            first = attemptFutures.get(0);
        }
        long t0 = System.nanoTime();
        first.completeExceptionally(new IllegalStateException("not leader 1"));
        long callbackElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        // 若仍在回调线程 Thread.sleep(10)，此处必然 >= 10ms；非阻塞 delayedExecutor 应 < 5ms
        assertThat(callbackElapsedMs).isLessThan(5L);

        // 等待第一次异步重试发出第 2 个 attempt 后再失败一次，验证最终第 3 次成功
        long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (attempts.get() < 2 && System.nanoTime() < waitDeadline) {
            Thread.sleep(2);
        }
        assertThat(attempts.get()).isEqualTo(2);
        CompletableFuture<RpcFrame> second;
        synchronized (attemptFutures) {
            second = attemptFutures.get(1);
        }
        long t1 = System.nanoTime();
        second.completeExceptionally(new IllegalStateException("not leader 2"));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1)).isLessThan(5L);

        assertThat(resultFuture.get(2, TimeUnit.SECONDS)).isEqualTo(bytes("after-retry"));
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    void gatewayConfigSwitchesHonorStrictPrecedenceAndDefaults() {
        // 默认 maxInFlight = 1024，asyncGet = true
        assertThat(GatewayRuntime.resolveMaxInFlight(Map.of(), k -> null, k -> null))
                .isEqualTo(GatewayRuntime.DEFAULT_GATEWAY_MAX_INFLIGHT)
                .isEqualTo(1024);
        assertThat(GatewayRuntime.resolveAsyncGetEnabled(Map.of(), k -> null, k -> null))
                .isTrue();

        // 优先级：CLI > JVM -D > ENV > 默认
        assertThat(GatewayRuntime.resolveAsyncGetEnabled(
                Map.of(), k -> null, k -> "false")).isFalse();
        assertThat(GatewayRuntime.resolveAsyncGetEnabled(
                Map.of(), k -> "true", k -> "false")).isTrue();
        assertThat(GatewayRuntime.resolveAsyncGetEnabled(
                Map.of("gateway-async-get", "false"), k -> "true", k -> "true")).isFalse();

        assertThat(GatewayRuntime.resolveMaxInFlight(
                Map.of(), k -> null, k -> "256")).isEqualTo(256);
        assertThat(GatewayRuntime.resolveMaxInFlight(
                Map.of(), k -> "512", k -> "256")).isEqualTo(512);
        assertThat(GatewayRuntime.resolveMaxInFlight(
                Map.of("gateway-max-inflight", "2048"), k -> "512", k -> "256")).isEqualTo(2048);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** 二进制安全的极简 RESP2 原始字节客户端（不做任何 UTF-8 转换）。 */
    private static final class RawBinaryRespClient implements AutoCloseable {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;

        RawBinaryRespClient(String host, int port) throws IOException {
            this.socket = new Socket(host, port);
            this.socket.setTcpNoDelay(true);
            this.socket.setSoTimeout(5_000);
            this.in = new BufferedInputStream(socket.getInputStream());
            this.out = socket.getOutputStream();
        }

        void sendRaw(String cmd, byte[]... args) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            buf.write(("*" + (1 + args.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] cmdBytes = cmd.getBytes(StandardCharsets.US_ASCII);
            buf.write(("$" + cmdBytes.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            buf.write(cmdBytes);
            buf.write('\r');
            buf.write('\n');
            for (byte[] arg : args) {
                buf.write(("$" + arg.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
                buf.write(arg);
                buf.write('\r');
                buf.write('\n');
            }
            out.write(buf.toByteArray());
        }

        void flush() throws IOException {
            out.flush();
        }

        String execSimple(String cmd, byte[]... args) throws IOException {
            sendRaw(cmd, args);
            flush();
            return readSimple();
        }

        byte[] execBulk(String cmd, byte[]... args) throws IOException {
            sendRaw(cmd, args);
            flush();
            return readBulk();
        }

        long execInt(String cmd, byte[]... args) throws IOException {
            sendRaw(cmd, args);
            flush();
            int prefix = in.read();
            if (prefix != ':') {
                throw new IOException("expected integer ':', got " + (char) prefix + readLine());
            }
            return Long.parseLong(readLine());
        }

        String execError(String cmd, byte[]... args) throws IOException {
            sendRaw(cmd, args);
            flush();
            int prefix = in.read();
            if (prefix != '-') {
                throw new IOException("expected error '-', got " + (char) prefix + readLine());
            }
            return readLine();
        }

        String readSimple() throws IOException {
            int prefix = in.read();
            if (prefix != '+') {
                throw new IOException("expected '+', got " + (char) prefix + readLine());
            }
            return readLine();
        }

        byte[] readBulk() throws IOException {
            int prefix = in.read();
            if (prefix != '$') {
                throw new IOException("expected '$', got " + (char) prefix + readLine());
            }
            int len = Integer.parseInt(readLine());
            if (len < 0) {
                return null;
            }
            byte[] data = new byte[len];
            int read = 0;
            while (read < len) {
                int n = in.read(data, read, len - read);
                if (n < 0) {
                    throw new EOFException("truncated bulk payload");
                }
                read += n;
            }
            if (in.read() != '\r' || in.read() != '\n') {
                throw new IOException("missing CRLF after bulk payload");
            }
            return data;
        }

        private String readLine() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            while (true) {
                int b = in.read();
                if (b < 0) {
                    throw new EOFException("unexpected EOF");
                }
                if (b == '\r') {
                    int lf = in.read();
                    if (lf != '\n') {
                        throw new IOException("expected LF after CR");
                    }
                    return line.toString(StandardCharsets.UTF_8);
                }
                line.write(b);
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
