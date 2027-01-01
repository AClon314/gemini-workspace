import {
  DEFAULT_PI_MODE_CONFIG,
  normalizeServerUrl,
  type PiModeConfig,
} from "@gemini-space/pi-mode-core";
import { browser } from "wxt/browser";
import {
  STORAGE_KEY,
  type FetchCallsRequestMessage,
  type FetchCallsResponseMessage,
} from "../../lib/protocol.js";

const enabledEl = document.getElementById("enabled") as HTMLInputElement;
const serverUrlEl = document.getElementById("serverUrl") as HTMLInputElement;
const readTokenEl = document.getElementById("readToken") as HTMLInputElement;
const statusEl = document.getElementById("status") as HTMLDivElement;
const formEl = document.getElementById("config-form") as HTMLFormElement;
const testBtn = document.getElementById("test-btn") as HTMLButtonElement;

function showStatus(text: string, kind: "ok" | "err"): void {
  statusEl.hidden = false;
  statusEl.className = `status ${kind}`;
  statusEl.textContent = text;
}

async function loadConfig(): Promise<PiModeConfig> {
  const result = await browser.storage.local.get(STORAGE_KEY);
  const saved = result[STORAGE_KEY];
  return {
    ...DEFAULT_PI_MODE_CONFIG,
    ...(saved && typeof saved === "object" ? (saved as Partial<PiModeConfig>) : {}),
  };
}

async function saveConfig(patch: Partial<PiModeConfig>): Promise<void> {
  const current = await loadConfig();
  await browser.storage.local.set({
    [STORAGE_KEY]: { ...current, ...patch },
  });
}

async function init(): Promise<void> {
  const cfg = await loadConfig();
  enabledEl.checked = cfg.enabled;
  serverUrlEl.value = cfg.serverUrl;
  readTokenEl.value = cfg.readToken;
}

enabledEl.addEventListener("change", () => {
  void saveConfig({ enabled: enabledEl.checked }).then(() => {
    showStatus(enabledEl.checked ? "Gemini Trace enabled." : "Gemini Trace disabled (native UI restored).", "ok");
  });
});

document.querySelectorAll<HTMLButtonElement>("[data-url]").forEach((btn) => {
  btn.addEventListener("click", () => {
    if (btn.dataset.url) serverUrlEl.value = btn.dataset.url;
  });
});

testBtn.addEventListener("click", () => {
  const serverUrl = normalizeServerUrl(serverUrlEl.value);
  const readToken = readTokenEl.value.trim();
  if (!readToken) {
    showStatus("Enter a read-only activity token first.", "err");
    return;
  }
  showStatus("Testing connection…", "ok");
  const req: FetchCallsRequestMessage = {
    type: "gw-pi:fetch-calls",
    params: { serverUrl, readToken },
  };
  void browser.runtime.sendMessage(req).then((raw: unknown) => {
    const res = raw as FetchCallsResponseMessage | undefined;
    if (!res) {
      showStatus("No response from background worker.", "err");
      return;
    }
    if (!res.ok) {
      showStatus(`Failed: ${res.error}`, "err");
      return;
    }
    showStatus(
      `Connected · ${res.data.activeSessions} live session(s), ${res.data.calls.length} recent call(s).`,
      "ok",
    );
  });
});

formEl.addEventListener("submit", (ev) => {
  ev.preventDefault();
  const serverUrl = normalizeServerUrl(serverUrlEl.value);
  const readToken = readTokenEl.value.trim();
  void saveConfig({
    enabled: enabledEl.checked,
    serverUrl,
    readToken,
  }).then(() => {
    showStatus("Settings saved.", "ok");
  });
});

void init();
