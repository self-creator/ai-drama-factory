package com.drama.server.repo;

import com.drama.server.model.entity.DistributionAccount;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DistributionAccountRepository extends JpaRepository<DistributionAccount, String> {

    List<DistributionAccount> findByOwnerIdOrderByCreatedAtDesc(String ownerId);

    List<DistributionAccount> findByOwnerIdAndPlatformId(String ownerId, String platformId);

    long countByPlatformId(String platformId);
}
