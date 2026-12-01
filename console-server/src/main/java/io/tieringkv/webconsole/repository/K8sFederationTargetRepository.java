package io.tieringkv.webconsole.repository;

import io.tieringkv.webconsole.domain.K8sFederationTarget;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** 多 K8s 集群联邦目标仓储（Wave 4 U2，ADR-0380）。 */
public interface K8sFederationTargetRepository extends JpaRepository<K8sFederationTarget, Long> {

    Optional<K8sFederationTarget> findByTargetKey(String targetKey);

    boolean existsByTargetKey(String targetKey);

    List<K8sFederationTarget> findAllByOrderByIdAsc();

    List<K8sFederationTarget> findByEnabledTrueOrderByIdAsc();
}
