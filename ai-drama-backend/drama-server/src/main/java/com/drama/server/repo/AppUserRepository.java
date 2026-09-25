package com.drama.server.repo;

import com.drama.server.model.entity.AppUser;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AppUserRepository extends JpaRepository<AppUser, String> {

    Optional<AppUser> findByUsername(String username);

    boolean existsByUsername(String username);

    List<AppUser> findByTeamId(String teamId);

    /**
     * 取用户行并加**悲观写锁**（{@code SELECT ... FOR UPDATE}）。
     *
     * <p>用途：订阅这类"先查再写"的业务，若并发双击两个请求同时读到"没领过"，
     * 就会双双发放（经典的 check-then-act 竞态）。把用户行锁住可把同用户的并发订阅串行化。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from AppUser u where u.id = :id")
    Optional<AppUser> findByIdForUpdate(@Param("id") String id);
}
