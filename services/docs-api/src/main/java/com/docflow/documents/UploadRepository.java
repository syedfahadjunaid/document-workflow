package com.docflow.documents;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface UploadRepository extends JpaRepository<Upload, UUID> {

    /** Reads and locks the upload row, so status changes (claim, accept, reject, expire) can't interleave. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from Upload u where u.id = :id")
    Optional<Upload> findForUpdate(UUID id);
}
