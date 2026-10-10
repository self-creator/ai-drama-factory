package com.drama.server.repo;

import com.drama.server.model.entity.NovelDirectProject;
import org.springframework.data.jpa.repository.JpaRepository;

/** 小说直通项目仓储。 */
public interface NovelDirectRepo extends JpaRepository<NovelDirectProject, Long> {
}
