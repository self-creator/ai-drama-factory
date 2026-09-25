package com.drama.server.repo;

import com.drama.server.model.entity.MarketOwnObservation;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;

public interface MarketOwnObservationRepository extends JpaRepository<MarketOwnObservation, String> {

    List<MarketOwnObservation> findByProjectIdOrderByObserveDateAsc(String projectId);

    List<MarketOwnObservation> findByObserveDate(LocalDate date);

    List<MarketOwnObservation> findByObserveDateGreaterThanEqualOrderByObserveDateAsc(LocalDate from);

    List<MarketOwnObservation> findByProjectIdAndObserveDate(String projectId, LocalDate date);

    long countByProjectId(String projectId);
}
