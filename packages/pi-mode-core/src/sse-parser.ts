import type { SseFrame } from "./types.js";

/**
 * Incremental Server-Sent Events (SSE) parser supporting arbitrary chunk boundaries
 * and CRLF / LF / CR line endings.
 */
export class SseParser {
  private buffer = "";
  private currentId: string | undefined;
  private currentEvent = "message";
  private dataLines: string[] = [];

  feed(chunk: string): SseFrame[] {
    if (!chunk) return [];
    const normalized = chunk.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
    this.buffer += normalized;

    const frames: SseFrame[] = [];
    let newlineIndex = this.buffer.indexOf("\n");

    while (newlineIndex !== -1) {
      const line = this.buffer.slice(0, newlineIndex);
      this.buffer = this.buffer.slice(newlineIndex + 1);
      const emitted = this.processLine(line);
      if (emitted) {
        frames.push(emitted);
      }
      newlineIndex = this.buffer.indexOf("\n");
    }

    return frames;
  }

  flush(): SseFrame[] {
    const frames: SseFrame[] = [];
    if (this.buffer.length > 0) {
      const trailing = this.buffer;
      this.buffer = "";
      const emitted = this.processLine(trailing);
      if (emitted) frames.push(emitted);
    }
    const finalFrame = this.dispatch();
    if (finalFrame) frames.push(finalFrame);
    return frames;
  }

  reset(): void {
    this.buffer = "";
    this.currentId = undefined;
    this.currentEvent = "message";
    this.dataLines = [];
  }

  private processLine(line: string): SseFrame | null {
    if (line === "") {
      return this.dispatch();
    }

    // Comment line (e.g. ": ping")
    if (line.startsWith(":")) {
      return null;
    }

    const colonIdx = line.indexOf(":");
    const field = colonIdx === -1 ? line : line.slice(0, colonIdx);
    let value = colonIdx === -1 ? "" : line.slice(colonIdx + 1);
    if (value.startsWith(" ")) {
      value = value.slice(1);
    }

    if (field === "event") {
      this.currentEvent = value || "message";
    } else if (field === "data") {
      this.dataLines.push(value);
    } else if (field === "id") {
      if (!value.includes("\0")) {
        this.currentId = value;
      }
    }
    return null;
  }

  private dispatch(): SseFrame | null {
    if (this.dataLines.length === 0) {
      this.currentEvent = "message";
      this.currentId = undefined;
      return null;
    }

    const frame: SseFrame = {
      id: this.currentId,
      event: this.currentEvent || "message",
      data: this.dataLines.join("\n"),
    };

    this.currentEvent = "message";
    this.currentId = undefined;
    this.dataLines = [];
    return frame;
  }
}

export function computeReconnectDelayMs(attempt: number, maxMs = 15_000): number {
  const safeAttempt = Math.max(0, Math.min(attempt, 10));
  const base = Math.min(maxMs, 1_000 * Math.pow(2, safeAttempt));
  const jitter = Math.floor(base * 0.2 * Math.random());
  return Math.min(maxMs, base + jitter);
}
