package io.tieringkv.webconsole.service;

import io.tieringkv.webconsole.config.ConsoleProperties;
import io.tieringkv.webconsole.domain.BackupRecord;
import io.tieringkv.webconsole.domain.BackupStatus;
import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.RestoreStatus;
import io.tieringkv.webconsole.repository.BackupRecordRepository;
import io.tieringkv.webconsole.resp.RespReply;
import io.tieringkv.webconsole.web.dto.KeyEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v6.5.1 Fix Wave A 控制面证伪测试：
 * 覆盖 P0-15（逻辑恢复严禁对不支持键类型先发 DEL）、P0-16（TS.RANGE 传 -inf +inf）。
 */
class WaveABackupAndKeyspaceFalsificationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    /** P0-15: 逻辑备份恢复遇到 stream/timeseries/vector/null 类型时，严禁发送 DEL 命令。 */
    @Test
    @SuppressWarnings("unchecked")
    void p0_15_logicalRestoreNeverDeletesUnsupportedKeyTypes() throws Exception {
        Path backupFile = tempDir.resolve("mixed.jsonl");
        String jsonl = String.join("\n",
                "{\"key\":\"k:str\",\"type\":\"string\",\"ttl\":-1,\"value\":\"hello\"}",
                "{\"key\":\"k:stream\",\"type\":\"stream\",\"ttl\":-1,\"value\":[\"1-0\"]}",
                "{\"key\":\"k:ts\",\"type\":\"timeseries\",\"ttl\":-1,\"value\":[[1000,\"42.5\"]]}",
                "{\"key\":\"k:vec\",\"type\":\"vector\",\"ttl\":-1,\"value\":[1.0,2.0]}",
                "{\"key\":\"k:nulltype\",\"type\":null,\"ttl\":-1,\"value\":\"raw\"}") + "\n";
        Files.writeString(backupFile, jsonl, StandardCharsets.UTF_8);

        ConsoleProperties props = new ConsoleProperties();
        props.getBackup().setDir(tempDir.toString());
        LocalBackupStorageBackend storage = new LocalBackupStorageBackend(props);

        BackupRecordRepository repo = mock(BackupRecordRepository.class);
        InstanceService instSvc = mock(InstanceService.class);
        RespGateway gateway = mock(RespGateway.class);

        DbInstance inst = new DbInstance();
        inst.setId(7L);
        inst.setName("inst-7");
        inst.setHost("127.0.0.1");
        inst.setPort(6379);

        BackupRecord rec = new BackupRecord();
        rec.setId(99L);
        rec.setInstanceId(7L);
        rec.setStatus(BackupStatus.SUCCESS);
        rec.setRestoreStatus(RestoreStatus.RESTORING);
        rec.setFileName("mixed.jsonl");
        when(repo.findById(99L)).thenReturn(Optional.of(rec));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(instSvc.require(7L)).thenReturn(inst);
        when(gateway.executeBatch(eq(inst), any())).thenAnswer(inv -> {
            List<List<byte[]>> cmds = inv.getArgument(1);
            return cmds.stream().map(c -> (RespReply) new RespReply.Simple("OK")).toList();
        });

        AuditService audit = mock(AuditService.class);
        BackupRestoreExecutor executor = new BackupRestoreExecutor(repo, instSvc, gateway, MAPPER, storage, audit);
        executor.runRestore(99L);

        assertThat(rec.getRestoreStatus()).isEqualTo(RestoreStatus.SUCCEEDED);

        ArgumentCaptor<List<List<byte[]>>> batchCaptor = ArgumentCaptor.forClass(List.class);
        verify(gateway).executeBatch(eq(inst), batchCaptor.capture());
        List<List<String>> sentCommands = batchCaptor.getValue().stream()
                .map(cmd -> cmd.stream().map(b -> new String(b, StandardCharsets.UTF_8)).toList())
                .toList();

        assertThat(sentCommands).containsExactly(
                List.of("DEL", "k:str"),
                List.of("SET", "k:str", "hello"));
        assertThat(sentCommands).noneMatch(cmd -> cmd.contains("k:stream")
                || cmd.contains("k:ts") || cmd.contains("k:vec") || cmd.contains("k:nulltype"));
    }

    /** P0-16: KeyspaceService 单键详情与批量导出均须向内核发送 TS.RANGE <key> -inf +inf。 */
    @Test
    void p0_16_keyspaceServiceQueriesTimeSeriesWithInfBounds() throws Exception {
        InstanceService instSvc = mock(InstanceService.class);
        RespGateway gateway = mock(RespGateway.class);
        AuditService audit = mock(AuditService.class);
        KeyspaceService service = new KeyspaceService(instSvc, gateway, audit);

        DbInstance inst = new DbInstance();
        inst.setId(3L);
        inst.setName("inst-3");

        RespReply.Array sampleReply = new RespReply.Array(List.of(
                new RespReply.Array(List.of(
                        new RespReply.Integer(1000L),
                        new RespReply.Bulk("99.5".getBytes(StandardCharsets.UTF_8))))));
        when(gateway.execute(eq(inst), eq("TS.RANGE"), eq("ts:cpu"), eq("-inf"), eq("+inf")))
                .thenReturn(sampleReply);

        Object single = service.value(inst, "ts:cpu", "timeseries");
        assertThat(single).isNotNull();

        List<Object> batch = service.readValuesBatch(inst, List.of(new KeyEntry("ts:cpu", "timeseries", -1)));
        assertThat(batch).hasSize(1);
        assertThat(batch.get(0)).isNotNull();

        verify(gateway, org.mockito.Mockito.times(2))
                .execute(eq(inst), eq("TS.RANGE"), eq("ts:cpu"), eq("-inf"), eq("+inf"));
    }
}
