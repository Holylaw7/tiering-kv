package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.BackupRecord;
import io.tieringkv.webconsole.domain.BackupStatus;
import io.tieringkv.webconsole.domain.BackupVerifyStatus;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.RestoreStatus;
import io.tieringkv.webconsole.repository.BackupRecordRepository;
import io.tieringkv.webconsole.resp.RespReply;
import io.tieringkv.webconsole.security.RequestBodySizeLimitFilter;
import io.tieringkv.webconsole.support.Text;
import io.tieringkv.webconsole.web.dto.KeyEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * PR #9 控制面门禁测试：
 * <ul>
 *   <li>P0-04 / D7-A：Export / Verify / Preview / Restore 对 Agent Memory（{@code am:v1:*}）、
 *       非 UTF-8 二进制（{@code base64:}）及不支持类型（{@code stream}）严格 Fail-Closed，零 DEL、零假绿；</li>
 *   <li>P2-05：{@link BackupSnapshotSupport#openSnapshotReader} 遇到 2 字节截断 GZIP 头必关闭底层输入流；</li>
 *   <li>P2-08：{@code console.request.max-body-bytes} 默认 2 MiB 且可配置覆盖；</li>
 *   <li>P1-11：{@code TieringKVBackupArchiveCorrupted} 两份告警清单均精确匹配 {@code VERIFY_BACKUP}。</li>
 * </ul>
 */
class LogicalBackupFailClosedTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void exportFailsClosedOnAgentMemoryKeyBinaryValueAndStreamWithoutPublishing(@TempDir Path dir) throws Exception {
        BackupRecordRepository repo = mock(BackupRecordRepository.class);
        InstanceService instSvc = mock(InstanceService.class);
        KeyspaceService ksSvc = mock(KeyspaceService.class);
        RespGateway gateway = mock(RespGateway.class);
        BackupCapacityService capSvc = mock(BackupCapacityService.class);

        DbInstance inst = instance(1L, "am-node");
        when(instSvc.require(1L)).thenReturn(inst);

        ConsoleProperties props = new ConsoleProperties();
        props.getBackup().setDir(dir.toString());
        props.getBackup().setCompress(false);
        LocalBackupStorageBackend storage = new LocalBackupStorageBackend(props);
        BackupExportExecutor exportExec = new BackupExportExecutor(
                repo, instSvc, ksSvc, gateway, MAPPER, props, storage, capSvc);

        // 1. Agent Memory K1 键（am:v1:rec:...）-> 立即 Fail-Closed，不落盘、释放容量
        BackupRecord r1 = newRecord(101L, 1L, "am-key.jsonl");
        when(repo.findById(101L)).thenReturn(Optional.of(r1));
        when(gateway.execute(eq(inst), eq("SCAN"), any(), any(), any(), any(), any()))
                .thenReturn(new RespReply.Array(List.of(
                        new RespReply.Bulk("0".getBytes(StandardCharsets.UTF_8)),
                        new RespReply.Array(List.of(
                                new RespReply.Bulk("am:v1:rec:abc:r1".getBytes(StandardCharsets.UTF_8)))))));
        exportExec.runExport(101L);
        assertThat(r1.getStatus()).isEqualTo(BackupStatus.FAILED);
        assertThat(r1.getVerifyStatus()).isEqualTo(BackupVerifyStatus.UNVERIFIED);
        assertThat(r1.getMessage()).contains("物理快照");
        assertThat(storage.exists("am-key.jsonl")).isFalse();
        verify(capSvc).release(101L, 0L);

        // 2. 非 UTF-8 二进制值（Text.decode 退化 base64:）-> 立即 Fail-Closed
        BackupRecord r2 = newRecord(102L, 1L, "bin-val.jsonl");
        when(repo.findById(102L)).thenReturn(Optional.of(r2));
        when(gateway.execute(eq(inst), eq("SCAN"), any(), any(), any(), any(), any()))
                .thenReturn(new RespReply.Array(List.of(
                        new RespReply.Bulk("0".getBytes(StandardCharsets.UTF_8)),
                        new RespReply.Array(List.of(
                                new RespReply.Bulk("k:bin".getBytes(StandardCharsets.UTF_8)))))));
        when(ksSvc.inspectBatch(eq(inst), any())).thenReturn(List.of(new KeyEntry("k:bin", "string", -1L)));
        String lossy = Text.decode(new byte[]{(byte) 0xFF, (byte) 0xFE, 0x00, 0x01});
        assertThat(lossy).startsWith(Text.BASE64_PREFIX);
        when(ksSvc.readValuesBatch(eq(inst), any())).thenReturn(List.of(lossy));
        exportExec.runExport(102L);
        assertThat(r2.getStatus()).isEqualTo(BackupStatus.FAILED);
        assertThat(r2.getMessage()).contains("base64:");
        assertThat(storage.exists("bin-val.jsonl")).isFalse();

        // 3. 非 UTF-8 二进制键名 -> 立即 Fail-Closed
        BackupRecord r3 = newRecord(103L, 1L, "bin-key.jsonl");
        when(repo.findById(103L)).thenReturn(Optional.of(r3));
        when(gateway.execute(eq(inst), eq("SCAN"), any(), any(), any(), any(), any()))
                .thenReturn(new RespReply.Array(List.of(
                        new RespReply.Bulk("0".getBytes(StandardCharsets.UTF_8)),
                        new RespReply.Array(List.of(
                                new RespReply.Bulk(new byte[]{(byte) 0xC3, 0x28}))))));
        exportExec.runExport(103L);
        assertThat(r3.getStatus()).isEqualTo(BackupStatus.FAILED);
        assertThat(r3.getMessage()).contains("非 UTF-8");

        // 4. STREAM 键 -> 立即 Fail-Closed
        BackupRecord r4 = newRecord(104L, 1L, "stream-key.jsonl");
        when(repo.findById(104L)).thenReturn(Optional.of(r4));
        when(gateway.execute(eq(inst), eq("SCAN"), any(), any(), any(), any(), any()))
                .thenReturn(new RespReply.Array(List.of(
                        new RespReply.Bulk("0".getBytes(StandardCharsets.UTF_8)),
                        new RespReply.Array(List.of(
                                new RespReply.Bulk("events:s1".getBytes(StandardCharsets.UTF_8)))))));
        when(ksSvc.inspectBatch(eq(inst), any())).thenReturn(List.of(new KeyEntry("events:s1", "stream", 600L)));
        when(ksSvc.readValuesBatch(eq(inst), any())).thenReturn(List.of(List.of("1-0")));
        exportExec.runExport(104L);
        assertThat(r4.getStatus()).isEqualTo(BackupStatus.FAILED);
        assertThat(r4.getMessage()).contains("stream");
        assertThat(storage.exists("stream-key.jsonl")).isFalse();
    }

    @Test
    void verifyPreviewAndRestoreFailClosedOnLegacyAgentMemoryAndBinaryArchives(@TempDir Path dir) throws Exception {
        BackupRecordRepository repo = mock(BackupRecordRepository.class);
        InstanceService instSvc = mock(InstanceService.class);
        RespGateway gateway = mock(RespGateway.class);
        AuditService audit = mock(AuditService.class);

        DbInstance inst = instance(2L, "restore-am");
        when(instSvc.require(2L)).thenReturn(inst);

        ConsoleProperties props = new ConsoleProperties();
        props.getBackup().setDir(dir.toString());
        LocalBackupStorageBackend storage = new LocalBackupStorageBackend(props);

        String legacyArchive = String.join("\n",
                "{\"key\":\"normal:k\",\"type\":\"string\",\"ttl\":-1,\"value\":\"ok\"}",
                "{\"key\":\"am:v1:rec:abc:m1\",\"type\":\"string\",\"ttl\":-1,\"value\":\"base64:QU0B\"}",
                "{\"key\":\"am:v1:ep:abc:s1:0\",\"type\":\"stream\",\"ttl\":600,\"value\":[\"1-0\"]}") + "\n";
        publish(storage, "legacy-am.jsonl", legacyArchive.getBytes(StandardCharsets.UTF_8));

        BackupRecord rec = newRecord(201L, 2L, "legacy-am.jsonl");
        rec.setStatus(BackupStatus.SUCCESS);
        when(repo.findById(201L)).thenReturn(Optional.of(rec));

        BackupVerificationService verifySvc = new BackupVerificationService(
                repo, instSvc, gateway, MAPPER, storage, audit);

        // 1. verify -> CORRUPTED（绝不标 VERIFIED）
        BackupService.BackupVerifyResult verifyRes = verifySvc.verify(201L);
        assertThat(verifyRes.status()).isEqualTo(BackupVerifyStatus.CORRUPTED);
        assertThat(verifyRes.message()).contains("Agent Memory");

        // 2. preview -> 包含明确阻断告警
        when(gateway.executeBatch(eq(inst), any())).thenReturn(List.of(
                new RespReply.Integer(0), new RespReply.Integer(0), new RespReply.Integer(0)));
        BackupService.RestorePreviewView preview = verifySvc.previewRestore(201L);
        assertThat(preview.warning()).contains("不支持逻辑恢复").contains("物理快照");

        // 3. restore -> 整卷预检直接 FAILED，零写命令（零 DEL）
        RespGateway restoreGateway = mock(RespGateway.class);
        BackupRestoreExecutor restoreExec = new BackupRestoreExecutor(
                repo, instSvc, restoreGateway, MAPPER, storage, audit);
        long restored = restoreExec.runRestore(201L);
        assertThat(restored).isZero();
        assertThat(rec.getRestoreStatus()).isEqualTo(RestoreStatus.FAILED);
        assertThat(rec.getRestoreMessage()).contains("物理快照");
        verifyNoInteractions(restoreGateway);
    }

    @Test
    void openSnapshotReaderClosesUnderlyingStreamWhenTruncatedGzipHeaderFails() throws Exception {
        AtomicBoolean closed = new AtomicBoolean(false);
        InputStream trackingStream = new ByteArrayInputStream(new byte[]{0x1f, (byte) 0x8b}) {
            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        };
        BackupStorageBackend backend = mock(BackupStorageBackend.class);
        when(backend.openInput("truncated.jsonl.gz")).thenReturn(trackingStream);

        assertThatThrownBy(() -> BackupSnapshotSupport.openSnapshotReader(backend, "truncated.jsonl.gz"))
                .isInstanceOf(IOException.class);
        assertThat(closed.get())
                .as("P2-05：截断 GZIP 头抛错时必须立即关闭底层输入流，杜绝 FD / S3 响应流泄漏")
                .isTrue();
    }

    @Test
    void requestMaxBodyBytesIsConfigurableWith2MiBDefaultAndAlertRulesMatchVerifyBackup() throws Exception {
        ConsoleProperties defaults = new ConsoleProperties();
        assertThat(defaults.getRequest().getMaxBodyBytes())
                .isEqualTo(RequestBodySizeLimitFilter.DEFAULT_MAX_BODY_BYTES);
        defaults.getRequest().setMaxBodyBytes(4L * 1024L * 1024L);
        assertThat(defaults.getRequest().getMaxBodyBytes()).isEqualTo(4L * 1024L * 1024L);

        // P1-11：核对两份 Prometheus 告警清单与代码埋点 VERIFY_BACKUP 精确一致
        Path repoRoot = Files.exists(Path.of("deploy/observability/prometheus-alerts.yaml"))
                ? Path.of(".") : Path.of("..");
        String standaloneAlerts = Files.readString(
                repoRoot.resolve("deploy/observability/prometheus-alerts.yaml"), StandardCharsets.UTF_8);
        String helmAlerts = Files.readString(
                repoRoot.resolve("deploy/helm/tiering-kv/templates/prometheusrule.yaml"), StandardCharsets.UTF_8);
        assertThat(standaloneAlerts)
                .contains("action=\"VERIFY_BACKUP\"")
                .doesNotContain("action=\"BACKUP_VERIFY\"");
        assertThat(helmAlerts)
                .contains("action=\"VERIFY_BACKUP\"")
                .doesNotContain("action=\"BACKUP_VERIFY\"");
    }

    private static BackupRecord newRecord(Long id, Long instanceId, String fileName) {
        BackupRecord r = new BackupRecord();
        r.setId(id);
        r.setInstanceId(instanceId);
        r.setFileName(fileName);
        return r;
    }

    private static DbInstance instance(Long id, String name) {
        DbInstance inst = new DbInstance();
        inst.setId(id);
        inst.setName(name);
        inst.setHost("127.0.0.1");
        inst.setPort(6379);
        return inst;
    }

    private static void publish(LocalBackupStorageBackend storage, String name, byte[] data) throws IOException {
        try (OutputStream out = storage.openTempOutput(name)) {
            out.write(data);
        }
        storage.publish(name);
    }
}
