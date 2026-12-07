package io.tieringkv.webconsole.repository;

import io.tieringkv.webconsole.domain.OidcAuthState;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;

/** OIDC 授权态仓储（Wave 8B / ADR-0390）。 */
public interface OidcAuthStateRepository extends JpaRepository<OidcAuthState, Long> {

    Optional<OidcAuthState> findByStateHash(String stateHash);

    @Modifying
    @Query("update OidcAuthState s set s.consumed = 1 where s.id = :id and s.consumed = 0 and s.expiresAt > :now")
    int consumeAtomically(@Param("id") Long id, @Param("now") LocalDateTime now);

    @Modifying
    @Query("delete from OidcAuthState s where s.expiresAt < :cutoff")
    int deleteExpiredBefore(@Param("cutoff") LocalDateTime cutoff);
}
