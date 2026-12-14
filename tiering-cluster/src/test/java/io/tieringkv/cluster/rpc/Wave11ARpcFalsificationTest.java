package io.tieringkv.cluster.rpc;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.epoll.Epoll;
import io.tieringkv.testkit.TestPorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave 11A（ADR-0399）底层 RPC 栈专项证伪测试：
 * <ul>
 *   <li>Linux 默认启用原生 Epoll，支持 {@code -Dtieringkv.cluster.rpc.transport=nio} 独立回退；</li>
 *   <li>红线 ②：{@code voidPromise()} + {@code exceptionCaught} + {@code channelInactive} 强杀对端快败
 *       （30s 超时请求在 &lt;1s 内全部失败且 {@code pendingCount() == 0}），重启后自动重连；</li>
 *   <li>25ms 周期超时清扫零 {@code pending} 泄漏；</li>
 *   <li>{@link RpcCodec.Decoder} 对 {@code payloadLength != length - 13} 畸形帧严格 Fail-Closed。</li>
 * </ul>
 */
class Wave11ARpcFalsificationTest {

    private String previousRpcTransport;

    @AfterEach
    void restoreProps() {
        if (previousRpcTransport == null) {
            System.clearProperty(RpcClient.TRANSPORT_PROPERTY);
        } else {
            System.setProperty(RpcClient.TRANSPORT_PROPERTY, previousRpcTransport);
        }
    }

    @Test
    void usesEpollByDefaultOnLinuxAndHonorsNioOverrideKillSwitch() throws Exception {
        previousRpcTransport = System.getProperty(RpcClient.TRANSPORT_PROPERTY);
        System.clearProperty(RpcClient.TRANSPORT_PROPERTY);

        int port = TestPorts.freePort();
        try (RpcServer server = new RpcServer(port);
             RpcClient client = new RpcClient()) {
            server.handler(req -> RpcFrame.wrapOwned(
                    req.requestId(), RpcMessageType.REQUEST_VOTE_RESPONSE, req.payload()));
            server.start();
            String expected = Epoll.isAvailable() ? "epoll" : "nio";
            assertThat(server.transportName()).isEqualTo(expected);
            assertThat(client.transportName()).isEqualTo(expected);
            RpcFrame reply = client.call(
                    new InetSocketAddress("127.0.0.1", server.boundPort()),
                    new RpcFrame(RequestId.next().value(), RpcMessageType.REQUEST_VOTE,
                            "ping".getBytes(StandardCharsets.UTF_8)),
                    3_000, 0).get(3, TimeUnit.SECONDS);
            assertThat(reply.payload()).isEqualTo("ping".getBytes(StandardCharsets.UTF_8));
            assertThat(client.connectionCount()).isEqualTo(1);
            assertThat(client.pendingCount()).isZero();
        }

        // 紧急回退开关 -Dtieringkv.cluster.rpc.transport=nio
        System.setProperty(RpcClient.TRANSPORT_PROPERTY, "nio");
        int nioPort = TestPorts.freePort();
        try (RpcServer server = new RpcServer(nioPort);
             RpcClient client = new RpcClient()) {
            server.handler(req -> RpcFrame.wrapOwned(
                    req.requestId(), RpcMessageType.REQUEST_VOTE_RESPONSE, req.payload()));
            server.start();
            assertThat(server.transportName()).isEqualTo("nio");
            assertThat(client.transportName()).isEqualTo("nio");
            RpcFrame reply = client.call(
                    new InetSocketAddress("127.0.0.1", server.boundPort()),
                    new RpcFrame(RequestId.next().value(), RpcMessageType.REQUEST_VOTE,
                            "nio-ok".getBytes(StandardCharsets.UTF_8)),
                    3_000, 0).get(3, TimeUnit.SECONDS);
            assertThat(reply.payload()).isEqualTo("nio-ok".getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void channelInactiveFailsInFlightRequestsFastWithoutWaitingForLongTimeoutAndReconnects() throws Exception {
        int port = TestPorts.freePort();
        CountDownLatch received = new CountDownLatch(1);
        RpcServer server = new RpcServer(port);
        // 异步处理器永不完成，模拟请求在途期间服务端强杀断连
        server.asyncHandler(req -> {
            received.countDown();
            return new CompletableFuture<>();
        });
        server.start();

        try (RpcClient client = new RpcClient()) {
            InetSocketAddress addr = new InetSocketAddress("127.0.0.1", port);
            int inflight = 40;
            List<CompletableFuture<RpcFrame>> futures = new ArrayList<>(inflight);
            for (int i = 0; i < inflight; i++) {
                futures.add(client.call(addr,
                        new RpcFrame(RequestId.next().value(), RpcMessageType.TXN_GET,
                                ("k-" + i).getBytes(StandardCharsets.UTF_8)),
                        30_000L, 0));
            }
            assertThat(received.await(3, TimeUnit.SECONDS)).isTrue();

            long killStart = System.nanoTime();
            server.close();

            for (CompletableFuture<RpcFrame> future : futures) {
                assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class);
            }
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - killStart);
            assertThat(elapsedMillis).isLessThan(2_000L);
            assertThat(client.pendingCount()).isZero();

            // 同端口重启后自动重连恢复
            try (RpcServer restarted = new RpcServer(port)) {
                restarted.handler(req -> RpcFrame.wrapOwned(
                        req.requestId(), RpcMessageType.TXN_GET_RESPONSE,
                        new byte[]{0, 'o', 'k'}));
                restarted.start();
                RpcFrame recovered = client.call(addr,
                        new RpcFrame(RequestId.next().value(), RpcMessageType.TXN_GET,
                                "k".getBytes(StandardCharsets.UTF_8)),
                        3_000L, 0).get(3, TimeUnit.SECONDS);
                assertThat(recovered.payload()).isEqualTo(new byte[]{0, 'o', 'k'});
                assertThat(client.pendingCount()).isZero();
            }
        }
    }

    @Test
    void timeoutSweeperFailsBlackholedRequestsAndLeavesZeroPendingLeak() throws Exception {
        int port = TestPorts.freePort();
        try (RpcServer blackhole = new RpcServer(port);
             RpcClient client = new RpcClient()) {
            blackhole.asyncHandler(req -> new CompletableFuture<>());
            blackhole.start();

            InetSocketAddress addr = new InetSocketAddress("127.0.0.1", port);
            int count = 60;
            List<CompletableFuture<RpcFrame>> futures = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                futures.add(client.call(addr,
                        new RpcFrame(RequestId.next().value(), RpcMessageType.TXN_GET,
                                ("bh-" + i).getBytes(StandardCharsets.UTF_8)),
                        100L, 0));
            }
            for (CompletableFuture<RpcFrame> future : futures) {
                assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(TimeoutException.class);
            }
            assertThat(client.pendingCount()).isZero();
        }
    }

    @Test
    void decoderRejectsMismatchedPayloadLengthFailClosed() {
        EmbeddedChannel channel = new EmbeddedChannel(new RpcCodec.Decoder());
        try {
            ByteBuf bad = Unpooled.buffer();
            bad.writeInt(13 + 4); // 声称载荷长度 4
            bad.writeLong(100L);
            bad.writeByte(RpcMessageType.TXN_GET.wireValue());
            bad.writeInt(999); // 实际 payloadLength 与 length - 13 不一致
            bad.writeInt(0x11223344);
            assertThatThrownBy(() -> channel.writeInbound(bad))
                    .hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasRootCauseMessage("bad payload length 999 for frame length 17");
        } finally {
            try {
                channel.finishAndReleaseAll();
            } catch (io.netty.handler.codec.DecoderException ignored) {
                // 故意投毒的残留缓冲在 finish() 触发 decodeLast 时再次拒绝属于预期行为
            }
        }
    }
}
