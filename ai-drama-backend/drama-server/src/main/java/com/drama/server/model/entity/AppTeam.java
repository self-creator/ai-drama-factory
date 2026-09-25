package com.drama.server.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/** 团队。邀请码加入，成员共享算力池。 */
@Entity
@Table(name = "app_team")
@Getter
@Setter
public class AppTeam {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false)
    private String name;

    /** 团队邀请码（唯一）。 */
    @Column(nullable = false, unique = true, length = 32)
    private String inviteCode;

    @Column(length = 36)
    private String ownerId;

    /** 团队级算力池余额。 */
    private long credits = 0;

    private String description;

    private boolean enabled = true;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
