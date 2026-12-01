package io.tieringkv.webconsole.repository;

import io.tieringkv.webconsole.domain.PitrRecoveryPlan;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/** PITR 隔离恢复审批计划台账仓库（Flyway V14）。 */
public interface PitrRecoveryPlanRepository extends JpaRepository<PitrRecoveryPlan, Long> {

    List<PitrRecoveryPlan> findByInstanceIdOrderByCreatedAtDesc(Long instanceId);

    List<PitrRecoveryPlan> findTop50ByOrderByCreatedAtDesc();
}
