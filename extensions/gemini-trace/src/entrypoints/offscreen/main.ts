import { browser } from "wxt/browser";
import type { OffscreenCommandMessage, OffscreenEventMessage } from "../../lib/protocol.js";
import { startFetchSseStream } from "../../lib/sse-runner.js";

const activeStreams = new Map<string, () => void>();

function postEvent(msg: OffscreenEventMessage): void {
  void browser.runtime.sendMessage(msg).catch(() => {
    // Background may be reloading
  });
}

browser.runtime.onMessage.addListener((raw: unknown) => {
  const msg = raw as OffscreenCommandMessage | undefined;
  if (!msg || msg.target !== "gw-pi-offscreen") return;

  if (msg.type === "stop") {
    const stop = activeStreams.get(msg.streamId);
    if (stop) {
      stop();
      activeStreams.delete(msg.streamId);
    }
    return;
  }

  if (msg.type === "start") {
    activeStreams.get(msg.streamId)?.();
    const stop = startFetchSseStream(msg.params, {
      onOpen() {
        postEvent({ source: "gw-pi-offscreen", type: "open", streamId: msg.streamId });
      },
      onFrame(frame) {
        postEvent({ source: "gw-pi-offscreen", type: "frame", streamId: msg.streamId, frame });
      },
      onError(error, status) {
        activeStreams.delete(msg.streamId);
        postEvent({ source: "gw-pi-offscreen", type: "error", streamId: msg.streamId, error, status });
      },
      onClose() {
        activeStreams.delete(msg.streamId);
        postEvent({ source: "gw-pi-offscreen", type: "close", streamId: msg.streamId });
      },
    });
    activeStreams.set(msg.streamId, stop);
  }
});
