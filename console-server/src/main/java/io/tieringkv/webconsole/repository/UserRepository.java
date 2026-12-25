package io.tieringkv.webconsole.repository;

import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/** 用户仓储。 */
public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByUsername(String username);

    Optional<User> findByExternalIssuerAndExternalSubject(String externalIssuer, String externalSubject);

    boolean existsByUsername(String username);

    long countByRoleAndStatus(Role role, int status);

    List<User> findByRoleAndStatus(Role role, int status);

    /** v7.3.3 M4-P2-06：按 ID 升序悲观行锁全部启用管理员，消除并发降级/禁用/删除清零管理员的 TOCTOU 窗口与死锁风险。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.role = :role AND u.status = :status ORDER BY u.id ASC")
    List<User> findAllByRoleAndStatusForUpdate(@Param("role") Role role, @Param("status") int status);

    Page<User> findByUsernameContainingOrderByIdAsc(String keyword, Pageable pageable);
}
