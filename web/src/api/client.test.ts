import { afterEach, describe, expect, it, vi } from "vitest";

import { browser, resetForTests, SIGN_IN_URL } from "../auth/session";
import { ApiError, apiFetch, query } from "./client";

const json = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });

describe("apiFetch", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    resetForTests();
    document.cookie = "DOCFLOW-XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT";
  });

  it("sends JSON with the CSRF header on POST, and none on GET", async () => {
    document.cookie = "DOCFLOW-XSRF-TOKEN=t0k";
    const fetchMock = vi.fn().mockImplementation(() => Promise.resolve(json(200, { ok: true })));
    vi.stubGlobal("fetch", fetchMock);

    await apiFetch("/api/x", { method: "POST", body: { a: 1 } });
    await apiFetch("/api/y");

    const [, post] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(post.headers).toMatchObject({ "X-XSRF-TOKEN": "t0k", "Content-Type": "application/json" });
    expect(post.body).toBe('{"a":1}');
    const [, get] = fetchMock.mock.calls[1] as [string, RequestInit];
    expect(get.headers).not.toHaveProperty("X-XSRF-TOKEN");
  });

  it("turns a problem response into an ApiError with the code and field errors", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(json(422, {
      detail: "Files of type text/html can't be uploaded.",
      code: "unsupported_type",
      errors: [{ field: "mimeType", message: "not allowed" }],
    })));

    const error = await apiFetch("/api/uploads", { method: "POST", body: {} }).catch((e: unknown) => e);

    expect(error).toBeInstanceOf(ApiError);
    const apiError = error as ApiError;
    expect(apiError.status).toBe(422);
    expect(apiError.code).toBe("unsupported_type");
    expect(apiError.messageFor("mimeType")).toBe("not allowed");
  });

  it("starts a sign-in when the session is gone", async () => {
    const assign = vi.spyOn(browser, "assign").mockImplementation(() => {});
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(new Response(null, { status: 401 })));

    await expect(apiFetch("/api/me")).rejects.toMatchObject({ status: 401 });
    expect(assign).toHaveBeenCalledWith(SIGN_IN_URL);
  });
});

describe("query", () => {
  it("keeps only the values that are set", () => {
    expect(query({ q: "policy", beforeId: undefined, includeArchived: false })).toBe("?q=policy");
    expect(query({ includeArchived: true })).toBe("?includeArchived=true");
    expect(query({})).toBe("");
  });
});
