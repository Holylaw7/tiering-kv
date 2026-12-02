package io.tieringkv;

import io.tieringkv.command.ScanCommand;
import io.tieringkv.config.TieringConfig;
import io.tieringkv.protocol.RespArray;
import io.tieringkv.protocol.RespBulkString;
import io.tieringkv.protocol.RespValue;
import io.tieringkv.storage.memory.MemTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Wave D2 tiering-server 证伪测试：P1-10 ScanCommand 溢出防护与 TieringConfig 边界校验。 */
class WaveD2ServerFalsificationTest {

    @TempDir
    Path tempDir;

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(RespValue v) {
        return new String(((RespBulkString) v).bytes(), StandardCharsets.UTF_8);
    }

    @Test
    void p1_10_scanCommandPreventsFromPlusCountIntegerOverflow() {
        MemTable mem = MemTable.create();
        for (int i = 0; i < 5; i++) {
            mem.put(utf8("k:" + i), utf8("v:" + i));
        }
        ScanCommand scan = new ScanCommand();
        // 第一页取 2 个键拿到非零游标（from = 2）
        RespArray first = (RespArray) scan.execute(List.of(utf8("0"), utf8("COUNT"), utf8("2")), mem);
        String cursor = text(first.values().get(0));
        assertThat(cursor).isNotEqualTo("0");

        // 第二页传入 COUNT = Integer.MAX_VALUE（旧代码 from + Integer.MAX_VALUE 负溢出返空且永不收敛）
        RespArray second = (RespArray) scan.execute(
                List.of(utf8(cursor), utf8("COUNT"), utf8(String.valueOf(Integer.MAX_VALUE))), mem);
        String nextCursor = text(second.values().get(0));
        RespArray page = (RespArray) second.values().get(1);
        assertThat(nextCursor).isEqualTo("0");
        assertThat(page.values()).hasSize(3);

        // 首游标传入超过 Integer.MAX_VALUE 的 COUNT 也必须正常返回全部键
        RespArray huge = (RespArray) scan.execute(
                List.of(utf8("0"), utf8("COUNT"), utf8(String.valueOf((long) Integer.MAX_VALUE + 999L))), mem);
        assertThat(text(huge.values().get(0))).isEqualTo("0");
        assertThat(((RespArray) huge.values().get(1)).values()).hasSize(5);
    }

    @Test
    void p1_10_tieringConfigValidateRejectsInvalidPortWorkersAndTlsPaths() throws Exception {
        Path badPort = tempDir.resolve("bad-port.yaml");
        Files.writeString(badPort, "server:\n  port: 70000\n");
        assertThatThrownBy(() -> TieringConfig.load(badPort).validate())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("server.port");

        Path badMgmtPort = tempDir.resolve("bad-mgmt.yaml");
        Files.writeString(badMgmtPort, "observability:\n  management-port: -1\n");
        assertThatThrownBy(() -> TieringConfig.load(badMgmtPort).validate())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("management-port");

        Path badWorkers = tempDir.resolve("bad-workers.yaml");
        Files.writeString(badWorkers, "worker:\n  shard-count: 0\n");
        assertThatThrownBy(() -> TieringConfig.load(badWorkers).validate())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("workers");

        Path badTls = tempDir.resolve("bad-tls.yaml");
        Files.writeString(badTls, "server:\n  tls:\n    enabled: true\n");
        assertThatThrownBy(() -> TieringConfig.load(badTls).validate())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cert-path");

        Path badMtls = tempDir.resolve("bad-mtls.yaml");
        Files.writeString(badMtls,
                "server:\n  tls:\n    enabled: true\n    cert-path: /a.crt\n    key-path: /a.key\n    require-client-auth: true\n");
        assertThatThrownBy(() -> TieringConfig.load(badMtls).validate())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ca-path");
    }
}
