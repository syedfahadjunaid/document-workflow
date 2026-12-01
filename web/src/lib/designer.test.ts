import { describe, expect, it } from "vitest";

import type { WorkflowDefinition } from "../api/types";
import {
  describeStep,
  dragAnnouncements,
  fromDefinition,
  isoDuration,
  moveStep,
  newStep,
  parseDuration,
  stepError,
  toStepInputs,
  type StepDraft,
} from "./designer";

const definition: WorkflowDefinition = {
  id: 7, key: "contract-approval", version: 3, name: "Contract approval", createdBy: "alice", createdAt: "2026-11-24T09:00:00Z",
  steps: [
    { number: 1, name: "Legal", approvers: { type: "GROUP", value: "legal" }, mode: "QUORUM", quorum: 2, dueIn: "PT48H",
      escalateTo: { type: "USER", value: "dora" } },
    { number: 2, name: "Manager", approvers: { type: "OWNER_MANAGER", value: null }, mode: "ANY", quorum: null, dueIn: null, escalateTo: null },
  ],
};

describe("designer", () => {
  it("turns a published version back into the same steps on save", () => {
    const draft = fromDefinition(definition);
    expect(draft.key).toBe("contract-approval");
    expect(draft.steps[0]).toMatchObject({ dueAmount: "2", dueUnit: "days", quorum: "2", escalateType: "USER", escalateValue: "dora" });

    expect(toStepInputs(draft.steps)).toEqual([
      { name: "Legal", approvers: { type: "GROUP", value: "legal" }, mode: "QUORUM", quorum: 2, dueIn: "P2D",
        escalateTo: { type: "USER", value: "dora" } },
      { name: "Manager", approvers: { type: "OWNER_MANAGER", value: null }, mode: "ANY", quorum: null, dueIn: null, escalateTo: null },
    ]);
  });

  it("sends no quorum unless the step needs one, and no escalation without a deadline", () => {
    const step = { ...newStep(1), approverValue: " finance ", quorum: "3", escalateType: "ROLE" as const, escalateValue: "DIRECTOR" };
    expect(toStepInputs([step])[0]).toEqual({
      name: "Step 1", approvers: { type: "GROUP", value: "finance" }, mode: "ANY", quorum: null, dueIn: null, escalateTo: null,
    });
  });

  it("writes and reads ISO-8601 deadlines", () => {
    expect(isoDuration(2, "days")).toBe("P2D");
    expect(isoDuration(36, "hours")).toBe("PT36H");
    expect(parseDuration("PT36H")).toEqual({ amount: 36, unit: "hours" });
    expect(parseDuration("P1DT12H")).toEqual({ amount: 36, unit: "hours" });
    expect(parseDuration("PT30M")).toEqual({ amount: 1, unit: "hours" });
    expect(parseDuration(null)).toBeNull();
    expect(parseDuration("garbage")).toBeNull();
  });

  it("moves a step and leaves the list alone for a move off either end", () => {
    expect(moveStep(["a", "b", "c"], 2, 0)).toEqual(["c", "a", "b"]);
    expect(moveStep(["a", "b", "c"], 0, 1)).toEqual(["b", "a", "c"]);
    const list = ["a", "b"];
    expect(moveStep(list, 0, -1)).toBe(list);
    expect(moveStep(list, 1, 2)).toBe(list);
  });

  it("finds the server's message for one step's field, nested fields included", () => {
    const errors = [{ field: "steps[1].approvers.value", message: "There is no group \"lgal\"." }, { field: "name", message: "Required" }];
    expect(stepError(errors, 1, "approvers")).toBe("There is no group \"lgal\".");
    expect(stepError(errors, 0, "approvers")).toBeUndefined();
    expect(stepError([{ field: "steps[10].name", message: "x" }], 1, "name")).toBeUndefined();
  });

  it("tells a screen reader which step moves where, by name and position", () => {
    const steps = fromDefinition(definition).steps;
    const [legal, manager] = steps as [StepDraft, StepDraft];
    const say = dragAnnouncements(steps);
    expect(say.onDragStart({ active: { id: manager.id } })).toMatch(/^Picked up Step "Manager", position 2 of 2\./);
    expect(say.onDragOver({ active: { id: manager.id }, over: { id: legal.id } })).toBe('Step "Manager" would move to position 1 of 2.');
    expect(say.onDragEnd({ active: { id: manager.id }, over: { id: legal.id } })).toBe('Step "Manager" dropped at position 1 of 2.');
    expect(say.onDragEnd({ active: { id: manager.id }, over: null })).toBe('Step "Manager" dropped where it was.');
    expect(say.onDragCancel({ active: { id: legal.id } })).toBe('Moving Step "Legal" was cancelled; it stays at position 1.');
  });

  it("reads each step out as a sentence", () => {
    const [legal, manager] = fromDefinition(definition).steps;
    expect(describeStep(legal!)).toBe("2 approvals from group legal, within 2 days, then user dora decides.");
    expect(describeStep(manager!)).toBe("Any one of the owner's manager decides.");
    expect(describeStep({ ...newStep(1), mode: "ALL" })).toBe("Everyone in group ? approves.");
  });
});
