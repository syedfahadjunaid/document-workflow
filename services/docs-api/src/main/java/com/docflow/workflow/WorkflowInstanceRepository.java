package com.docflow.workflow;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface WorkflowInstanceRepository extends JpaRepository<WorkflowInstance, Long> {

    /**
     * Reads the review and locks its row until the transaction ends. Every decision, delegation,
     * escalation and withdrawal takes this lock first, so two people acting on the same review take
     * turns: in an ANY step exactly one decision wins, the other finds its task closed.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from WorkflowInstance i where i.id = :id")
    Optional<WorkflowInstance> findForUpdate(long id);

    List<WorkflowInstance> findByDocumentIdOrderByIdDesc(long documentId);
}
