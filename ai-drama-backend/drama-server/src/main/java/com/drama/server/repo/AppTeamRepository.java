package com.drama.server.repo;

import com.drama.server.model.entity.AppTeam;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface AppTeamRepository extends JpaRepository<AppTeam, String> {

    Optional<AppTeam> findByInviteCode(String inviteCode);

    boolean existsByName(String name);
}
