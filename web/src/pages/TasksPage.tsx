import { Link } from "react-router";

import { useMyTasks } from "../api/hooks";
import { Badge, Card, EmptyState, ErrorText, PageHeader, Spinner, TableWrap, tableClass, tdClass, thClass } from "../components/ui";
import { formatDateTime } from "../lib/format";

/** The signed-in user's open review tasks, oldest first. */
export function TasksPage() {
  const tasks = useMyTasks();
  return (
    <>
      <PageHeader title="My tasks" subtitle="Documents waiting for your decision. Open one to approve, reject or delegate it." />
      <Card>
        {tasks.isPending ? (
          <Spinner />
        ) : tasks.error ? (
          <ErrorText error={tasks.error} />
        ) : tasks.data.length === 0 ? (
          <EmptyState>Nothing waits for you.</EmptyState>
        ) : (
          <TableWrap>
            <table className={tableClass}>
              <thead>
                <tr>
                  <th className={thClass}>Document</th>
                  <th className={thClass}>Step</th>
                  <th className={thClass}>Assigned</th>
                  <th className={thClass}>Due</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100">
                {tasks.data.map((task) => (
                  <tr key={task.taskId}>
                    <td className={tdClass}>
                      <Link to={`/documents/${task.documentId}`} className="font-medium text-indigo-700 hover:underline">
                        {task.documentTitle}
                      </Link>{" "}
                      <span className="text-slate-500">v{task.versionNumber}</span>
                    </td>
                    <td className={tdClass}>
                      {task.stepName}{" "}
                      {task.kind === "ESCALATION" && <Badge className="bg-red-50 text-red-800 ring-red-200">Escalated to you</Badge>}
                      {task.kind === "DELEGATED" && <Badge className="bg-indigo-50 text-indigo-800 ring-indigo-200">Delegated to you</Badge>}
                    </td>
                    <td className={tdClass}>{formatDateTime(task.assignedAt)}</td>
                    <td className={tdClass}>{task.dueAt ? formatDateTime(task.dueAt) : "—"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </TableWrap>
        )}
      </Card>
    </>
  );
}
