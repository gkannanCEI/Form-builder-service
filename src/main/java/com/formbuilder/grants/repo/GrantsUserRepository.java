package com.formbuilder.grants.repo;

import com.formbuilder.grants.entity.GrantsUser;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface GrantsUserRepository extends JpaRepository<GrantsUser, Long> {

    Optional<GrantsUser> findByUsername(String username);

    Optional<GrantsUser> findByEmail(String email);

    Optional<GrantsUser> findFirstByUsernameOrEmail(String username, String email);
}
