import { Route, Routes } from "react-router";

import type { Me } from "./api/types";
import { Layout } from "./components/Layout";
import { AuditPage } from "./pages/AuditPage";
import { CompliancePage } from "./pages/CompliancePage";
import { DashboardPage } from "./pages/DashboardPage";
import { DocumentPage } from "./pages/DocumentPage";
import { FolderPage } from "./pages/FolderPage";
import { HomePage } from "./pages/HomePage";
import { NotFoundPage } from "./pages/NotFoundPage";
import { PermissionsPage } from "./pages/PermissionsPage";
import { SearchPage } from "./pages/SearchPage";
import { TasksPage } from "./pages/TasksPage";
import { WorkflowDesignerPage } from "./pages/WorkflowDesignerPage";
import { WorkflowsPage } from "./pages/WorkflowsPage";

/** The signed-in app. Rendered only once /api/me succeeded (see AuthGate). */
export function App({ me }: { me: Me }) {
  return (
    <Routes>
      <Route element={<Layout me={me} />}>
        <Route index element={<HomePage />} />
        <Route path="folders/:id" element={<FolderPage />} />
        <Route path="folders/:id/permissions" element={<PermissionsPage />} />
        <Route path="documents/:id" element={<DocumentPage />} />
        <Route path="search" element={<SearchPage />} />
        <Route path="tasks" element={<TasksPage />} />
        <Route path="workflows" element={<WorkflowsPage />} />
        <Route path="workflows/new" element={<WorkflowDesignerPage />} />
        <Route path="workflows/:key/edit" element={<WorkflowDesignerPage />} />
        <Route path="dashboard" element={<DashboardPage />} />
        <Route path="audit" element={<AuditPage />} />
        <Route path="compliance" element={<CompliancePage />} />
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}
