package io.tieringkv.webconsole.repository;

import io.tieringkv.webconsole.domain.Role;
import io.tieringkv.webconsole.domain.User;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** 用户仓储。 */
public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByUsername(String username);

    Optional<User> findByExternalIssuerAndExternalSubject(String externalIssuer, String externalSubject);

    boolean existsByUsername(String username);

    long countByRoleAndStatus(Role role, int status);

    List<User> findByRoleAndStatus(Role role, int status);

    Page<User> findByUsernameContainingOrderByIdAsc(String keyword, Pageable pageable);
}
