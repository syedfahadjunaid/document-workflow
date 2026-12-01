import { describe, expect, it } from "vitest";

import { barWidth, fillWeeks, formatHours } from "./dashboard";

describe("dashboard helpers", () => {
  it("says durations the way people do", () => {
    expect(formatHours(null)).toBe("—");
    expect(formatHours(0.004)).toBe("< 1 min");
    expect(formatHours(0.02)).toBe("1 min");
    expect(formatHours(0.75)).toBe("45 min");
    expect(formatHours(6)).toBe("6 h");
    expect(formatHours(6.46)).toBe("6.5 h");
    expect(formatHours(72)).toBe("3 days");
    expect(formatHours(80)).toBe("3.3 days");
  });

  it("lists every week of the period, empty ones included, starting on Mondays", () => {
    const weeks = fillWeeks({
      since: "2026-11-04T10:00:00Z", // a Wednesday: its week starts on Monday the 2nd
      generatedAt: "2026-11-24T10:00:00Z",
      weeks: [{ weekStart: "2026-11-09T00:00:00Z", approved: 3, rejected: 1, withdrawn: 0 }],
    });
    expect(weeks.map((w) => w.weekStart)).toEqual([
      "2026-11-02T00:00:00.000Z", "2026-11-09T00:00:00.000Z", "2026-11-16T00:00:00.000Z", "2026-11-23T00:00:00.000Z",
    ]);
    expect(weeks[1]).toMatchObject({ approved: 3, rejected: 1, total: 4 });
    expect(weeks[0]?.total).toBe(0);
  });

  it("starts a Sunday's week on the Monday before", () => {
    const [first] = fillWeeks({ since: "2026-11-22T23:00:00Z", generatedAt: "2026-11-23T01:00:00Z", weeks: [] });
    expect(first?.weekStart).toBe("2026-11-16T00:00:00.000Z");
  });

  it("sizes bars against the largest", () => {
    expect(barWidth(3, 4)).toBe("75%");
    expect(barWidth(1, 3)).toBe("33.3%");
    expect(barWidth(0, 0)).toBe("0%");
  });
});
