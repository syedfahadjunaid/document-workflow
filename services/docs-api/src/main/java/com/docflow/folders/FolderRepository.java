package com.docflow.folders;

import org.springframework.data.jpa.repository.JpaRepository;

/** Folders, filtered to the current tenant by Hibernate ({@code @TenantId}) and by row-level security. */
interface FolderRepository extends JpaRepository<Folder, Long> {
}
