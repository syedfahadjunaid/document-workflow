import { describe, expect, it } from "vitest";

import { describeSearchStatus, describeTextStatus, resultRange } from "./search";

describe("resultRange", () => {
  it("shows which results a page holds", () => {
    expect(resultRange(0, 20, 57)).toBe("1–20 of 57");
    expect(resultRange(2, 20, 57)).toBe("41–57 of 57");
    expect(resultRange(0, 20, 0)).toBe("No results");
  });
});

describe("describeSearchStatus", () => {
  it("explains where a document stands with search", () => {
    expect(describeSearchStatus({ textStatus: "DONE", characters: 1234, truncated: false, failure: null, indexPending: false }))
      .toBe(`Text searchable · ${(1234).toLocaleString()} characters`);
    expect(describeSearchStatus({ textStatus: "PENDING", characters: null, truncated: false, failure: null, indexPending: true }))
      .toBe("Reading the text… · latest change being indexed…");
    expect(describeSearchStatus({ textStatus: "FAILED", characters: null, truncated: false, failure: "unreadable", indexPending: false }))
      .toBe("File couldn't be read");
  });

  it("tells a file the extractor gave up on from a broken one", () => {
    expect(describeTextStatus("FAILED", "gave_up")).toMatch(/gave up/);
    expect(describeTextStatus("FAILED", "unreadable")).toMatch(/couldn't be read/);
    expect(describeTextStatus("FAILED", "quarantined")).toMatch(/virus scanner flagged/);
  });
});
