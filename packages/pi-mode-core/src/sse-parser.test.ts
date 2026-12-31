import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { SseParser, computeReconnectDelayMs } from "./sse-parser.js";

describe("SseParser", () => {
  it("parses frames split across arbitrary chunk boundaries and ignores ping comments", () => {
    const parser = new SseParser();

    const f1 = parser.feed(": ping\n\nid: 10\nevent: call.star");
    assert.equal(f1.length, 0);

    const f2 = parser.feed("ted\ndata: {\"eventId\":10}\n\n");
    assert.equal(f2.length, 1);
    assert.deepEqual(f2[0], {
      id: "10",
      event: "call.started",
      data: "{\"eventId\":10}",
    });

    const f3 = parser.feed("event: resync\r\ndata: line1\r\ndata: line2\r\n\r\n");
    assert.equal(f3.length, 1);
    assert.deepEqual(f3[0], {
      id: undefined,
      event: "resync",
      data: "line1\nline2",
    });
  });

  it("bounds reconnect backoff delay", () => {
    const d0 = computeReconnectDelayMs(0, 15_000);
    assert.ok(d0 >= 1_000 && d0 <= 1_200);
    const d10 = computeReconnectDelayMs(10, 15_000);
    assert.ok(d10 <= 15_000);
  });
});
