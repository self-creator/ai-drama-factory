package com.drama.server.repo;

import com.drama.server.model.entity.NovelLibraryItem;
import org.springframework.data.jpa.repository.JpaRepository;

/** 小说库仓储。 */
public interface NovelLibraryRepo extends JpaRepository<NovelLibraryItem, Long> {
}
