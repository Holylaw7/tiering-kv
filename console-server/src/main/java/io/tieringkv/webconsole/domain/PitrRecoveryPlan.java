package io.tieringkv.webconsole.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** PITR 隔离目录离线恢复审批计划实体（Wave 4 K3-3，Flyway V14，ADR-0378）。 */
@Entity
@Table(name = "pitr_recovery_plan")
public class PitrRecoveryPlan {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "instance_id", nullable = false)
    private Long instanceId;

    @Column(name = "instance_name", nullable = false, length = 128)
    private String instanceName;

    @Column(name = "base_snapshot_id", nullable = false, length = 128)
    private String baseSnapshotId;

    @Column(name = "target_mode", nullable = false, length = 16)
    private String targetMode;

    @Column(name = "target_timestamp_ms", nullable = false)
    private long targetTimestampMs;

    @Column(name = "target_data_dir", nullable = false, length = 512)
    private String targetDataDir;

    @Column(name = "archive_backend", nullable = false, length = 32)
    private String archiveBackend;

    @Column(name = "archive_location", nullable = false, length = 512)
    private String archiveLocation;

    @Column(name = "segments_to_replay", nullable = false)
    private long segmentsToReplay;

    @Column(name = "clear_barriers_crossed", nullable = false)
    private int clearBarriersCrossed;

    @Column(name = "vector_scope", nullable = false, length = 96)
    private String vectorScope;

    @Column(name = "cli_command", nullable = false, columnDefinition = "TEXT")
    private String cliCommand;

    @Column(nullable = false, length = 24)
    private String status;

    @Column(name = "approved_by", nullable = false, length = 64)
    private String approvedBy;

    @Column(length = 255)
    private String note;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void onCreate() {
        if (this.createdAt == null) {
            this.createdAt = LocalDateTime.now();
        }
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getInstanceId() {
        return instanceId;
    }

    public void setInstanceId(Long instanceId) {
        this.instanceId = instanceId;
    }

    public String getInstanceName() {
        return instanceName;
    }

    public void setInstanceName(String instanceName) {
        this.instanceName = instanceName;
    }

    public String getBaseSnapshotId() {
        return baseSnapshotId;
    }

    public void setBaseSnapshotId(String baseSnapshotId) {
        this.baseSnapshotId = baseSnapshotId;
    }

    public String getTargetMode() {
        return targetMode;
    }

    public void setTargetMode(String targetMode) {
        this.targetMode = targetMode;
    }

    public long getTargetTimestampMs() {
        return targetTimestampMs;
    }

    public void setTargetTimestampMs(long targetTimestampMs) {
        this.targetTimestampMs = targetTimestampMs;
    }

    public String getTargetDataDir() {
        return targetDataDir;
    }

    public void setTargetDataDir(String targetDataDir) {
        this.targetDataDir = targetDataDir;
    }

    public String getArchiveBackend() {
        return archiveBackend;
    }

    public void setArchiveBackend(String archiveBackend) {
        this.archiveBackend = archiveBackend;
    }

    public String getArchiveLocation() {
        return archiveLocation;
    }

    public void setArchiveLocation(String archiveLocation) {
        this.archiveLocation = archiveLocation;
    }

    public long getSegmentsToReplay() {
        return segmentsToReplay;
    }

    public void setSegmentsToReplay(long segmentsToReplay) {
        this.segmentsToReplay = segmentsToReplay;
    }

    public int getClearBarriersCrossed() {
        return clearBarriersCrossed;
    }

    public void setClearBarriersCrossed(int clearBarriersCrossed) {
        this.clearBarriersCrossed = clearBarriersCrossed;
    }

    public String getVectorScope() {
        return vectorScope;
    }

    public void setVectorScope(String vectorScope) {
        this.vectorScope = vectorScope;
    }

    public String getCliCommand() {
        return cliCommand;
    }

    public void setCliCommand(String cliCommand) {
        this.cliCommand = cliCommand;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getApprovedBy() {
        return approvedBy;
    }

    public void setApprovedBy(String approvedBy) {
        this.approvedBy = approvedBy;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
