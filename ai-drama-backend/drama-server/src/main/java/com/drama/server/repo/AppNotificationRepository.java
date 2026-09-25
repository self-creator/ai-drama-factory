package com.drama.server.repo;

import com.drama.server.model.entity.AppNotification;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AppNotificationRepository extends JpaRepository<AppNotification, String> {

    List<AppNotification> findByUserIdOrderByCreatedAtDesc(String userId);

    List<AppNotification> findByUserIdOrderByCreatedAtDesc(String userId, Pageable pageable);

    long countByUserIdAndReadFalse(String userId);

    void deleteByUserId(String userId);
}
