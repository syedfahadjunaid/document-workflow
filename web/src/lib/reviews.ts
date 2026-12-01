import type { ApproverRule, StepMode } from "../api/types";

/** "group legal", "role DIRECTOR", "fred", "the owner's manager". */
export function describeApprovers(rule: ApproverRule): string {
  switch (rule.type) {
    case "GROUP":
      return `group ${rule.value}`;
    case "ROLE":
      return `role ${rule.value}`;
    case "USER":
      return rule.value ?? "";
    case "OWNER_MANAGER":
      return "the owner's manager";
  }
}

/** "any one decides", "everyone approves", "2 approvals". */
export function describeMode(mode: StepMode, quorum: number | null): string {
  switch (mode) {
    case "ANY":
      return "any one decides";
    case "ALL":
      return "everyone approves";
    case "QUORUM":
      return `${quorum} approvals`;
  }
}

/** ISO-8601 durations as the API sends them: "PT48H" -> "48 h", "P2D" -> "2 d", "PT30M" -> "30 min". */
export function describeDuration(iso: string | null): string | null {
  if (!iso) return null;
  const match = /^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?)?$/.exec(iso);
  if (!match) return iso;
  const [, days, hours, minutes] = match;
  return [days && `${days} d`, hours && `${hours} h`, minutes && `${minutes} min`].filter(Boolean).join(" ") || iso;
}
