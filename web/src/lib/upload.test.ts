import { afterEach, describe, expect, it, vi } from "vitest";

import { mimeTypeOf, sha256Hex, titleFromFileName, uploadFile } from "./upload";

const json = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });

describe("sha256Hex", () => {
  it("matches the well-known digest of 'abc'", async () => {
    expect(await sha256Hex(new Blob(["abc"]))).toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  });
});

describe("helpers", () => {
  it("guesses a type from the extension when the browser gives none", () => {
    expect(mimeTypeOf({ name: "notes.MD", type: "" })).toBe("text/markdown");
    expect(mimeTypeOf({ name: "x.pdf", type: "application/pdf" })).toBe("application/pdf");
    expect(mimeTypeOf({ name: "x.exe", type: "" })).toBe("application/octet-stream");
  });

  it("derives a title from the file name", () => {
    expect(titleFromFileName("Travel policy v2.pdf")).toBe("Travel policy v2");
    expect(titleFromFileName(".env")).toBe(".env");
  });
});

describe("uploadFile", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("hashes, starts, PUTs the bytes with the signed headers, then completes", async () => {
    const steps: string[] = [];
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(json(201, {
        uploadId: "u-1", alreadyStored: false, expiresAt: "2026-11-24T10:15:00Z",
        uploadUrl: "http://localhost:5980/docflow-blobs/acme/staging/u-1?X-Amz-Signature=s",
        uploadHeaders: { "x-amz-checksum-sha256": "ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=" },
      }))
      .mockResolvedValueOnce(new Response(null, { status: 200 }))
      .mockResolvedValueOnce(json(200, { id: 7, title: "Notes" }));
    vi.stubGlobal("fetch", fetchMock);
    const file = new File(["abc"], "notes.txt", { type: "text/plain" });

    const document = await uploadFile(file, { kind: "newDocument", folderId: 3, title: "Notes" }, (s) => steps.push(s));

    expect(document).toMatchObject({ id: 7 });
    expect(steps).toEqual(["hashing", "starting", "uploading", "verifying"]);
    const [startUrl, start] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(startUrl).toBe("/api/uploads");
    expect(JSON.parse(start.body as string)).toEqual({
      folderId: 3, title: "Notes", fileName: "notes.txt", mimeType: "text/plain", sizeBytes: 3,
      sha256: "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
    });
    const [putUrl, put] = fetchMock.mock.calls[1] as [string, RequestInit];
    expect(putUrl).toContain("/docflow-blobs/acme/staging/u-1");
    expect(put).toMatchObject({ method: "PUT", credentials: "omit", headers: { "x-amz-checksum-sha256": expect.any(String) } });
    expect(fetchMock.mock.calls[2]?.[0]).toBe("/api/uploads/u-1/complete");
  });

  it("skips the PUT when the content is already stored", async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(json(201, { uploadId: "u-2", alreadyStored: true, uploadUrl: null, uploadHeaders: {}, expiresAt: "x" }))
      .mockResolvedValueOnce(json(200, { id: 8 }));
    vi.stubGlobal("fetch", fetchMock);

    await uploadFile(new File(["abc"], "a.txt", { type: "text/plain" }), { kind: "newVersion", documentId: 8, basedOnVersion: 1 });

    expect(fetchMock).toHaveBeenCalledTimes(2);
    const [, start] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(JSON.parse(start.body as string)).toMatchObject({ documentId: 8, basedOnVersion: 1 });
    expect(fetchMock.mock.calls[1]?.[0]).toBe("/api/uploads/u-2/complete");
  });
});
