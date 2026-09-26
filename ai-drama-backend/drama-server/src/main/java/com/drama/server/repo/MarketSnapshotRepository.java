package com.drama.server.repo;

import com.drama.server.model.entity.MarketSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;

public interface MarketSnapshotRepository extends JpaRepository<MarketSnapshot, String> {

    List<MarketSnapshot> findByCollectedDateOrderByRankAsc(LocalDate date);

    List<MarketSnapshot> findByPlatformAndCollectedDateOrderByRankAsc(String platform, LocalDate date);

    List<MarketSnapshot> findByCollectedDateGreaterThanEqualOrderByCollectedDateDesc(LocalDate from);

    long countByCollectedDate(LocalDate date);

    /** 去重：同平台同日同标题算同一条。 */
    List<MarketSnapshot> findByPlatformAndCollectedDateAndTitle(String platform, LocalDate date, String title);

    /**
     * 清掉某数据源某日期的全部快照 —— 重采时"先删后插"用。
     *
     * <p>为什么按 (sourceId, collectedDate) 而不是再带上 platform：一次采集代表
     * "该源该日的完整榜单"，带上 platform 会让红果这种一次返回多个赛道的源删不干净。
     * 自带 {@code @Transactional} 是因为它会在无事务的采集流程里被直接调用。
     */
    @Modifying
    @Transactional
    @Query("delete from MarketSnapshot s where s.sourceId = :sourceId and s.collectedDate = :date")
    int deleteBySourceAndDate(@Param("sourceId") String sourceId, @Param("date") LocalDate date);

    /** 最近的采集日（降序去重），用来判断"数据新鲜度"。 */
    @Query("select distinct s.collectedDate from MarketSnapshot s order by s.collectedDate desc")
    List<LocalDate> distinctCollectedDatesDesc();

    /** 某日期的全部来源 id。 */
    @Query("select distinct s.sourceId from MarketSnapshot s where s.collectedDate = :date")
    List<String> distinctSourcesOfDate(@Param("date") LocalDate date);
}
