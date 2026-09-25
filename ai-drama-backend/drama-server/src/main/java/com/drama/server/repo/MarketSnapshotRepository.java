package com.drama.server.repo;

import com.drama.server.model.entity.MarketSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;

public interface MarketSnapshotRepository extends JpaRepository<MarketSnapshot, String> {

    List<MarketSnapshot> findByCollectedDateOrderByRankAsc(LocalDate date);

    List<MarketSnapshot> findByPlatformAndCollectedDateOrderByRankAsc(String platform, LocalDate date);

    List<MarketSnapshot> findByCollectedDateGreaterThanEqualOrderByCollectedDateDesc(LocalDate from);

    long countByCollectedDate(LocalDate date);

    /** 去重：同平台同日同标题算同一条。 */
    List<MarketSnapshot> findByPlatformAndCollectedDateAndTitle(String platform, LocalDate date, String title);
}
