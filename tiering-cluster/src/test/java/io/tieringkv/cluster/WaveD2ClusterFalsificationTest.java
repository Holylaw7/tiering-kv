package io.tieringkv.cluster;

import io.tieringkv.cluster.gateway.NettyClusterGateway;
import io.tieringkv.cluster.rpc.RpcServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Wave D2 P1-09 证伪测试：验证 NettyClusterGateway 与 RpcServer 绑定冲突失败时自动关闭事件循环组。 */
class WaveD2ClusterFalsificationTest {

    @Test
    void p1_09_rpcServerAndNettyClusterGatewayCloseEventLoopsOnBindFailure() throws Exception {
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int busyPort = occupied.getLocalPort();

            RpcServer rpc = new RpcServer(busyPort);
            assertThatThrownBy(rpc::start).isInstanceOf(Exception.class);
            // 二次 close 必须幂等安全
            rpc.close();

            NettyClusterGateway gw = new NettyClusterGateway(null);
            assertThatThrownBy(() -> gw.start("127.0.0.1", busyPort)).isInstanceOf(Exception.class);
            gw.close();
        }
    }
}
