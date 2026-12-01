import type { ScanView } from "../api/types";
import { formatDateTime } from "../lib/format";
import { Badge } from "./ui";

/**
 * What the virus scanner said about a version's file. Every upload is scanned before it is
 * accepted, so "not scanned yet" only appears for files stored before scanning existed, until the
 * background scan reaches them.
 */
export function ScanBadge({ scan }: { scan: ScanView | null }) {
  if (scan?.status === "INFECTED") {
    return (
      <Badge className="bg-red-100 text-red-800 ring-1 ring-red-200">
        Quarantined: {scan.signature}
      </Badge>
    );
  }
  if (scan?.status === "CLEAN") {
    return (
      <span className="text-xs text-emerald-700" title={scan.scannedAt ? `Scanned ${formatDateTime(scan.scannedAt)}` : undefined}>
        ✓ Scanned
      </span>
    );
  }
  return <span className="text-xs text-slate-500" title="Stored before virus scanning; the background scan will check it">Not scanned yet</span>;
}
