package io.tieringkv.webconsole.repository;

import io.tieringkv.webconsole.domain.BackupSchedule;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/** 定时备份策略仓储（v6.1.0 A2）。 */
public interface BackupScheduleRepository extends JpaRepository<BackupSchedule, Long> {

    List<BackupSchedule> findAllByOrderByIdDesc();

    List<BackupSchedule> findByInstanceIdOrderByIdDesc(Long instanceId);

    boolean existsByName(String name);

    boolean existsByNameAndIdNot(String name, Long id);

    List<BackupSchedule> findByEnabledTrueAndNextRunAtLessThanEqualOrderByNextRunAtAsc(LocalDateTime now);

    /**
     * 原子认领到期策略并推进 nextRunAt（v6.5.2 P1-23）：
     * 防止多副本在租约边界重叠时重复触发同一计划。
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update BackupSchedule s set s.nextRunAt = :nextRunAt "
            + "where s.id = :id and s.enabled = true and s.nextRunAt <= :now")
    int claimDueSchedule(@Param("id") Long id,
                         @Param("now") LocalDateTime now,
                         @Param("nextRunAt") LocalDateTime nextRunAt);
}
