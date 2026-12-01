package com.docflow.workflow;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

interface StepTaskRepository extends JpaRepository<StepTask, Long> {

    List<StepTask> findByInstanceIdOrderByIdAsc(long instanceId);

    /**
     * The review a task belongs to, if the task is this person's. Only the id: the task itself is
     * read after the review is locked, so a decision never works from a stale copy.
     */
    @Query("select t.instanceId from StepTask t where t.id = :taskId and t.assignee = :assignee")
    Optional<Long> instanceOfTaskAssignedTo(long taskId, String assignee);
}
