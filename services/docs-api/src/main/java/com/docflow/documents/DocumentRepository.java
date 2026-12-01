package com.docflow.documents;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface DocumentRepository extends JpaRepository<Document, Long> {

    /**
     * Reads the document and locks its row ({@code SELECT ... FOR UPDATE}) until the transaction
     * ends. Used when adding a version: two uploads for the same document queue up here, so the
     * second sees the first one's version and gets a clean 409 instead of a numbering race.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from Document d where d.id = :id")
    Optional<Document> findForUpdate(long id);
}
