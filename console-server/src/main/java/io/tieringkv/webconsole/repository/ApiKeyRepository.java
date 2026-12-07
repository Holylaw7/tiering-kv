package io.tieringkv.webconsole.repository;

import io.tieringkv.webconsole.domain.ApiKey;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** API Key 仓储（Wave 8A / ADR-0389）。 */
public interface ApiKeyRepository extends JpaRepository<ApiKey, Long> {

    Optional<ApiKey> findByKeyPrefix(String keyPrefix);

    boolean existsByKeyPrefix(String keyPrefix);

    List<ApiKey> findByOwnerUserIdOrderByCreatedAtDesc(Long ownerUserId);

    List<ApiKey> findAllByOrderByCreatedAtDesc();

    long countByOwnerUserIdAndStatus(Long ownerUserId, int status);

    @Modifying
    @Query("update ApiKey k set k.lastUsedAt = :usedAt, k.lastUsedIp = :usedIp where k.id = :id")
    int touchLastUsed(@Param("id") Long id,
                      @Param("usedAt") LocalDateTime usedAt,
                      @Param("usedIp") String usedIp);
}
