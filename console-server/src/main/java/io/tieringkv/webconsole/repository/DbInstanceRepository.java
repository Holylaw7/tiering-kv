package io.tieringkv.webconsole.repository;

import io.tieringkv.webconsole.domain.DbInstance;
import io.tieringkv.webconsole.domain.InstanceStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 实例仓储。 */
public interface DbInstanceRepository extends JpaRepository<DbInstance, Long> {

    List<DbInstance> findAllByOrderByIdAsc();

    List<DbInstance> findByEnabledTrueOrderByIdAsc();

    Optional<DbInstance> findByName(String name);

    boolean existsByHostAndPort(String host, int port);

    /**
     * 定向刷新实例探测状态（v6.5.2 P1-19）：绝不使用 detached 实体整行 save，
     * 防止覆盖管理员并发修改的口令/TLS 参数或复活已删除实例。
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update DbInstance i set i.status = :status, "
            + "i.version = coalesce(:version, i.version), "
            + "i.lastProbeAt = :probeAt, i.updatedAt = :probeAt "
            + "where i.id = :id")
    int updateProbeStatus(@Param("id") Long id,
                          @Param("status") InstanceStatus status,
                          @Param("version") String version,
                          @Param("probeAt") LocalDateTime probeAt);
}
