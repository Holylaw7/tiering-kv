package io.tieringkv.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.tieringkv.command.CommandEngine;
import io.tieringkv.command.CommandRegistry;
import io.tieringkv.config.ServerConfig;
import io.tieringkv.monitor.MetricsRegistry;
import io.tieringkv.network.tcp.TieringKvServer;
import io.tieringkv.protocol.RespDouble;
import io.tieringkv.protocol.RespEncoder;
import io.tieringkv.protocol.RespVersion;
import io.tieringkv.storage.memory.MemTable;
import io.tieringkv.storage.memory.MemoryManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Wave 3 protocol & server P2 falsification tests:
 * M2-P2-01 (RESP3 special doubles encode as ,nan / ,inf / ,-inf),
 * M2-P2-04 (protocol error sets closing flag and prevents executing subsequent pipelined commands),
 * M2-P2-05 (single legal 10 MiB GET succeeds over real TCP without 8 MiB hard-limit disconnect),
 * M2-P2-08 (malformed Stream/JSON inputs return controlled RESP errors without disconnecting client).
 */
class Wave3ProtocolAndServerP2FalsificationTest {

    @Test
    void m2_p2_01_resp3SpecialDoublesFollowStandardSpecAndResp2FallbackAvoidsIllegalIntegers() {
        assertThat(encode(new RespDouble(Double.NaN), RespVersion.RESP3)).isEqualTo(",nan\r\n");
        assertThat(encode(new RespDouble(Double.POSITIVE_INFINITY), RespVersion.RESP3)).isEqualTo(",inf\r\n");
        assertThat(encode(new RespDouble(Double.NEGATIVE_INFINITY), RespVersion.RESP3)).isEqualTo(",-inf\r\n");
        assertThat(encode(new RespDouble(1.5), RespVersion.RESP3)).isEqualTo(",1.5\r\n");

        assertThat(encode(new RespDouble(Double.NaN), RespVersion.RESP2)).isEqualTo("$3\r\nnan\r\n");
        assertThat(encode(new RespDouble(Double.POSITIVE_INFINITY), RespVersion.RESP2)).isEqualTo("$3\r\ninf\r\n");
        assertThat(encode(new RespDouble(Double.NEGATIVE_INFINITY), RespVersion.RESP2)).isEqualTo("$4\r\n-inf\r\n");
        assertThat(encode(new RespDouble(1.5), RespVersion.RESP2)).isEqualTo(":1.5\r\n");
    }

    private static String encode(RespDouble value, RespVersion version) {
        ByteBuf buf = Unpooled.buffer();
        try {
            RespEncoder.write(buf, value, version);
            return buf.toString(StandardCharsets.US_ASCII);
        } finally {
            buf.release();
        }
    }

    @Test
    @Timeout(15)
    void m2_p2_04_requestLevelProtocolErrorStopsPipelinedFollowupExecution() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);
        try (TieringKvServer server = new TieringKvServer(
                new ServerConfig("127.0.0.1", 0), engine, new MetricsRegistry())) {
            server.start();
            // Send a malformed request (array with integer command name :1) pipelined immediately with SET pwned 1
            byte[] payload = ("*1\r\n:1\r\n*3\r\n$3\r\nSET\r\n$5\r\npwned\r\n$1\r\n1\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
            try (Socket sock = new Socket("127.0.0.1", server.boundPort())) {
                sock.setSoTimeout(3_000);
                sock.getOutputStream().write(payload);
                sock.getOutputStream().flush();
                byte[] resp = sock.getInputStream().readAllBytes();
                String text = new String(resp, StandardCharsets.US_ASCII);
                assertThat(text).startsWith("-ERR");
                assertThat(text).doesNotContain("+OK");
            }
            // Key MUST NOT have been written by the pipelined SET after protocol error
            assertThat(mem.get("pwned".getBytes(StandardCharsets.US_ASCII))).isNull();
        }
    }

    @Test
    @Timeout(20)
    void m2_p2_05_singleLegalTenMegabyteGetSucceedsWithoutHardLimitKill() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(64L << 20));
        byte[] key = "big10m".getBytes(StandardCharsets.US_ASCII);
        int valueLen = 10 * 1024 * 1024; // 10 MiB > default 8 MiB hard-limit, <= 16 MiB max-string-bytes
        byte[] val = new byte[valueLen];
        Arrays.fill(val, (byte) 'Z');
        mem.put(key, val);

        MetricsRegistry metrics = new MetricsRegistry();
        CommandEngine engine = new CommandEngine(CommandRegistry.createDefault(), mem);
        try (TieringKvServer server = new TieringKvServer(
                new ServerConfig("127.0.0.1", 0), engine, metrics)) {
            server.start();
            try (Socket sock = new Socket("127.0.0.1", server.boundPort())) {
                sock.setSoTimeout(10_000);
                OutputStream out = sock.getOutputStream();
                BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), 65_536);

                // 1) Request single legal 10 MiB GET
                out.write("*2\r\n$3\r\nGET\r\n$6\r\nbig10m\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();

                String header = readLine(in);
                assertThat(header).isEqualTo("$" + valueLen);
                byte[] received = readExact(in, valueLen);
                assertThat(received).hasSize(valueLen);
                assertThat(received[0]).isEqualTo((byte) 'Z');
                assertThat(received[valueLen - 1]).isEqualTo((byte) 'Z');
                assertThat(readExact(in, 2)).isEqualTo("\r\n".getBytes(StandardCharsets.US_ASCII));

                // 2) Connection MUST remain healthy and answer subsequent PING
                out.write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                assertThat(readLine(in)).isEqualTo("+PONG");
            }
            assertThat(metrics.slowClientDisconnects()).isZero();
        }
    }

    @Test
    @Timeout(15)
    void m2_p2_08_malformedStreamAndJsonInputsReturnControlledErrorsWithoutDisconnect() throws Exception {
        MemTable mem = MemTable.create(new MemoryManager(32L << 20));
        mem.put("strkey".getBytes(StandardCharsets.US_ASCII), "plain".getBytes(StandardCharsets.US_ASCII));
        var mmMetrics = new io.tieringkv.observability.MultiModelMetricsRegistry();
        CommandEngine engine = new CommandEngine(
                CommandRegistry.createDefaultWithRuntime(
                        () -> "", java.util.Map.of(), null, mmMetrics, null, null, null, null, null, null,
                        java.util.List.of(
                                new io.tieringkv.command.JsonCommand("json.set", mmMetrics),
                                new io.tieringkv.command.JsonCommand("json.get", mmMetrics))),
                mem);
        MetricsRegistry metrics = new MetricsRegistry();
        try (TieringKvServer server = new TieringKvServer(
                new ServerConfig("127.0.0.1", 0), engine, metrics)) {
            server.start();
            try (Socket sock = new Socket("127.0.0.1", server.boundPort())) {
                sock.setSoTimeout(3_000);
                OutputStream out = sock.getOutputStream();
                BufferedInputStream in = new BufferedInputStream(sock.getInputStream());

                // 1) XGROUP CREATE bad id
                assertThat(sendCmd(out, in, "XGROUP", "CREATE", "s1", "g1", "notanid")).startsWith("-ERR");
                // 2) XREAD bad id & wrongtype
                assertThat(sendCmd(out, in, "XREAD", "STREAMS", "s1", "bad-id")).startsWith("-ERR");
                assertThat(sendCmd(out, in, "XREAD", "STREAMS", "strkey", "0-0")).startsWith("-WRONGTYPE");
                // 3) XREADGROUP missing group / bad id / wrongtype
                assertThat(sendCmd(out, in, "XREADGROUP", "GROUP", "nogrp", "c1", "STREAMS", "s1", ">"))
                        .startsWith("-NOGROUP");
                assertThat(sendCmd(out, in, "XREADGROUP", "GROUP", "g1", "c1", "STREAMS", "s1", "badid"))
                        .startsWith("-ERR");
                assertThat(sendCmd(out, in, "XREADGROUP", "GROUP", "g1", "c1", "STREAMS", "strkey", ">"))
                        .startsWith("-WRONGTYPE");
                // 4) XACK / XPENDING / XCLAIM wrongtype & bad min-idle
                assertThat(sendCmd(out, in, "XACK", "strkey", "g1", "1-0")).startsWith("-WRONGTYPE");
                assertThat(sendCmd(out, in, "XPENDING", "strkey", "g1")).startsWith("-WRONGTYPE");
                assertThat(sendCmd(out, in, "XAUTOCLAIM", "s1", "g1", "c1", "notalong")).startsWith("-ERR");
                // 5) JSON malformed array indices ($[-], $[99999999999999999999])
                assertThat(sendCmd(out, in, "JSON.SET", "j1", "$", "[1,2,3]")).isEqualTo("+OK");
                assertThat(sendCmd(out, in, "JSON.GET", "j1", "$[-]")).startsWith("-ERR");
                assertThat(sendCmd(out, in, "JSON.GET", "j1", "$[99999999999999999999]")).startsWith("-ERR");

                // Connection MUST still be alive and respond to PING!
                assertThat(sendCmd(out, in, "PING")).isEqualTo("+PONG");
            }
            assertThat(metrics.unexpectedDisconnects()).isZero();
        }
    }

    private static String sendCmd(OutputStream out, InputStream in, String... parts) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append('*').append(parts.length).append("\r\n");
        for (String p : parts) {
            byte[] bytes = p.getBytes(StandardCharsets.UTF_8);
            sb.append('$').append(bytes.length).append("\r\n").append(p).append("\r\n");
        }
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
        return readLine(in);
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int prev = -1;
        int cur;
        while ((cur = in.read()) != -1) {
            if (prev == '\r' && cur == '\n') {
                sb.setLength(sb.length() - 1);
                return sb.toString();
            }
            sb.append((char) cur);
            prev = cur;
        }
        throw new IOException("Unexpected EOF while reading RESP line (partial=" + sb + ")");
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new IOException("Unexpected EOF at " + off + "/" + len);
            }
            off += n;
        }
        return buf;
    }
}
