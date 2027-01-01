import { createI18n, normalizeLocale } from "@gemini-workspace/i18n";
import {
  PI_MODE_INLINE_ATTR,
  PI_MODE_OVERLAY_ID,
  createShadowHost,
  detectGeminiTheme,
  findLatestTurnAnchor,
  removeAllInlineCards,
  setPiModeRootFlag,
  type ShadowMount,
} from "./dom-anchor.js";
import {
  clusterSubagentLanes,
  extractPrimaryArgHint,
  formatDuration,
  formatShortSessionId,
  type SubagentClusterSummary,
} from "./session-clustering.js";
import { PiModeStore, type PiModeState } from "./store.js";
import { ActivityStreamClient } from "./stream-client.js";
import { PI_MODE_INLINE_CARD_STYLES, PI_MODE_OVERLAY_STYLES } from "./styles.js";
import {
  DEFAULT_PI_MODE_CONFIG,
  normalizeServerUrl,
  type ActivityCallRecord,
  type PiModeConfig,
  type PlatformAdapter,
} from "./types.js";

export interface PiModeController {
  readonly store: PiModeStore;
  toggleEnabled(): Promise<void>;
  setEnabled(enabled: boolean): Promise<void>;
  openDrawer(): void;
  closeDrawer(): void;
  openSettings(): void;
  refresh(): Promise<void>;
  destroy(): void;
}

export async function mountPiMode(adapter: PlatformAdapter): Promise<PiModeController> {
  // Clean up any stale instance if remounted
  document.getElementById(PI_MODE_OVERLAY_ID)?.remove();
  removeAllInlineCards();

  const saved = await adapter.loadConfig().catch(() => ({}));
  const initialConfig: PiModeConfig = {
    ...DEFAULT_PI_MODE_CONFIG,
    ...saved,
  };

  const store = new PiModeStore(initialConfig);
  const stream = new ActivityStreamClient(adapter, store);

  let overlayMount: ShadowMount | null = null;
  let overlayContainer: HTMLDivElement | null = null;
  let inlineMount: ShadowMount | null = null;
  let inlineContainer: HTMLDivElement | null = null;
  let currentTheme: "light" | "dark" = detectGeminiTheme();
  let destroyed = false;

  const ensureOverlayMounted = () => {
    if (overlayMount) return;
    overlayMount = createShadowHost(PI_MODE_OVERLAY_ID);
    overlayMount.host.setAttribute("data-theme", currentTheme);
    const style = document.createElement("style");
    style.textContent = PI_MODE_OVERLAY_STYLES;
    overlayContainer = document.createElement("div");
    overlayMount.shadow.append(style, overlayContainer);
    document.body.appendChild(overlayMount.host);
  };

  const unmountOverlay = () => {
    if (overlayMount) {
      overlayMount.destroy();
      overlayMount = null;
      overlayContainer = null;
    }
  };

  const unmountInlineCard = () => {
    if (inlineMount) {
      inlineMount.destroy();
      inlineMount = null;
      inlineContainer = null;
    }
    removeAllInlineCards();
  };

  const syncInlineCard = (state: PiModeState, cluster: SubagentClusterSummary) => {
    if (!state.config.enabled || cluster.activeLanes.length === 0) {
      unmountInlineCard();
      return;
    }

    const anchor = findLatestTurnAnchor();
    if (!anchor || !anchor.parentElement) {
      unmountInlineCard();
      return;
    }

    if (!inlineMount) {
      inlineMount = createShadowHost();
      inlineMount.host.setAttribute(PI_MODE_INLINE_ATTR, "1");
      inlineMount.host.setAttribute("data-theme", currentTheme);
      const style = document.createElement("style");
      style.textContent = PI_MODE_INLINE_CARD_STYLES;
      inlineContainer = document.createElement("div");
      inlineMount.shadow.append(style, inlineContainer);
    }

    if (inlineMount.host.previousElementSibling !== anchor) {
      anchor.insertAdjacentElement("afterend", inlineMount.host);
    }
    inlineMount.host.setAttribute("data-theme", currentTheme);

    if (!inlineContainer) return;

    const dotClass = cluster.runningCallCount > 0
      ? "running"
      : cluster.activeLanes.some((l) => l.status === "error")
        ? "error"
        : "";
    const labelText = cluster.runningCallCount > 0
      ? `${cluster.runningCallCount} running · ${cluster.activeLanes.length} session${cluster.activeLanes.length > 1 ? "s" : ""}`
      : `${cluster.activeLanes.length} active session${cluster.activeLanes.length > 1 ? "s" : ""}`;

    const chipsHtml = cluster.activeLanes
      .slice(0, 4)
      .map((lane) => {
        const cls = lane.status === "running" ? "running" : lane.status === "error" ? "error" : "";
        return `<button class="gw-chip ${cls}" data-action="focus-lane" data-session="${esc(lane.mcpSessionId)}" title="${esc(lane.latestToolSummary)}">${esc(lane.shortId)} · ${esc(lane.latestToolSummary)}</button>`;
      })
      .join("");

    inlineContainer.innerHTML = `
      <div class="gw-inline-card">
        <span class="gw-inline-label"><span class="gw-dot ${dotClass}"></span>${esc(labelText)}</span>
        <div class="gw-inline-chips">${chipsHtml}</div>
        <button class="gw-open-btn" data-action="open-drawer">Trace</button>
      </div>
    `;

    inlineContainer.querySelectorAll<HTMLButtonElement>("[data-action]").forEach((btn) => {
      btn.addEventListener("click", (e) => {
        e.stopPropagation();
        const action = btn.dataset.action;
        if (action === "open-drawer") {
          store.setDrawerOpen(true);
          void adapter.saveConfig({ drawerOpen: true });
        } else if (action === "focus-lane" && btn.dataset.session) {
          store.pinSession(btn.dataset.session);
          store.setDrawerOpen(true);
          void adapter.saveConfig({ pinnedSessionId: btn.dataset.session, drawerOpen: true });
        }
      });
    });
  };

  const render = (state: PiModeState) => {
    if (destroyed) return;
    currentTheme = detectGeminiTheme();
    setPiModeRootFlag(state.config.enabled);

    if (!state.config.enabled) {
      unmountInlineCard();
      unmountOverlay();
      return;
    }

    ensureOverlayMounted();
    if (!overlayMount || !overlayContainer) return;
    overlayMount.host.setAttribute("data-theme", currentTheme);

    const cluster = clusterSubagentLanes({
      calls: state.calls,
      sessions: state.sessions,
      pinnedSessionId: state.config.pinnedSessionId,
    });

    syncInlineCard(state, cluster);

    const dockHtml = renderDock(state, cluster);
    const drawerHtml = state.config.drawerOpen ? renderDrawer(state, cluster) : "";
    const settingsHtml = state.settingsOpen ? renderSettingsModal(state.config) : "";

    overlayContainer.innerHTML = `${dockHtml}${drawerHtml}${settingsHtml}`;
    bindOverlayEvents(overlayContainer, state, store, stream, adapter);
  };

  const unsubscribeStore = store.subscribe(render);

  const unsubscribeConfig = adapter.onConfigChange?.((patch) => {
    const prev = store.getState().config;
    store.updateConfig(patch);
    const next = store.getState().config;
    if (!next.enabled) {
      stream.stop();
    } else if (
      !prev.enabled
      || prev.serverUrl !== next.serverUrl
      || prev.readToken !== next.readToken
    ) {
      stream.start();
    }
  });

  // Observe theme changes and Gemini SPA turn updates lightly
  const themeObserver = new MutationObserver(() => {
    const nextTheme = detectGeminiTheme();
    if (nextTheme !== currentTheme) {
      currentTheme = nextTheme;
      render(store.getState());
    }
  });
  themeObserver.observe(document.documentElement, { attributes: true, attributeFilter: ["class", "data-theme"] });
  if (document.body) {
    themeObserver.observe(document.body, { attributes: true, attributeFilter: ["class"] });
  }

  // On-demand timer: only ticks while at least one call is actively running
  let tickTimer: ReturnType<typeof setInterval> | null = null;
  const syncTickTimer = (state: PiModeState): void => {
    const needsTick = !destroyed && state.config.enabled && state.calls.some((c) => c.status === "running");
    if (needsTick && tickTimer === null) {
      tickTimer = setInterval(() => {
        if (destroyed) return;
        const latest = store.getState();
        if (!latest.config.enabled || !latest.calls.some((c) => c.status === "running")) {
          if (tickTimer !== null) {
            clearInterval(tickTimer);
            tickTimer = null;
          }
          return;
        }
        render(latest);
      }, 1_500);
    } else if (!needsTick && tickTimer !== null) {
      clearInterval(tickTimer);
      tickTimer = null;
    }
  };
  const unsubscribeTick = store.subscribe(syncTickTimer);

  // Initial render + stream connect
  const initialState = store.getState();
  render(initialState);
  syncTickTimer(initialState);
  if (initialState.config.enabled) {
    stream.start();
  }

  const setEnabled = async (enabled: boolean): Promise<void> => {
    store.updateConfig({ enabled });
    await adapter.saveConfig({ enabled });
    if (enabled) {
      stream.start();
    } else {
      stream.stop();
    }
  };

  return {
    store,
    async toggleEnabled() {
      const next = !store.getState().config.enabled;
      await setEnabled(next);
    },
    setEnabled,
    openDrawer() {
      if (!store.getState().config.enabled) {
        void setEnabled(true);
      }
      store.setDrawerOpen(true);
      void adapter.saveConfig({ drawerOpen: true });
    },
    closeDrawer() {
      store.setDrawerOpen(false);
      void adapter.saveConfig({ drawerOpen: false });
    },
    openSettings() {
      if (!store.getState().config.enabled) {
        void setEnabled(true);
      }
      store.setSettingsOpen(true);
    },
    async refresh() {
      await stream.refreshSnapshot();
    },
    destroy() {
      destroyed = true;
      if (tickTimer !== null) {
        clearInterval(tickTimer);
        tickTimer = null;
      }
      unsubscribeTick();
      themeObserver.disconnect();
      unsubscribeStore();
      unsubscribeConfig?.();
      stream.stop();
      setPiModeRootFlag(false);
      unmountInlineCard();
      unmountOverlay();
    },
  };
}

function renderDock(state: PiModeState, cluster: SubagentClusterSummary): string {
  const dotClass = cluster.runningCallCount > 0
    ? "running"
    : state.connectionState;

  const i18n = createI18n(normalizeLocale(typeof navigator !== "undefined" ? navigator.language : "en"));
  const latestCall = state.calls[0];
  let title = i18n.t("app.name");
  let sub = "";

  if (state.connectionState === "unauthorized") {
    sub = i18n.t("common.status.auth_required");
  } else if (state.connectionState === "error") {
    sub = i18n.t("common.status.offline");
  } else if (state.connectionState === "reconnecting" || state.connectionState === "connecting") {
    sub = i18n.t("common.status.connecting");
  } else if (cluster.runningCallCount > 0) {
    title = `${cluster.runningCallCount} running`;
    sub = cluster.runningSessionCount > 1
      ? `${cluster.runningSessionCount} sessions`
      : (latestCall ? latestCall.tool : "active");
  } else if (cluster.concurrentCount > 1) {
    title = `${cluster.concurrentCount} sessions`;
    sub = latestCall ? latestCall.tool : "idle";
  } else if (latestCall) {
    sub = `${latestCall.tool} · ${formatDuration(latestCall.durationMs)}`;
  } else {
    sub = i18n.t("common.status.connected");
  }

  return `
    <div class="gw-dock" role="region" aria-label="${esc(i18n.t("app.name"))}">
      <button class="gw-dock-main" data-action="toggle-drawer" title="${esc(i18n.t("web.drawer.title"))}">
        <span class="gw-dot ${dotClass}"></span>
        <span class="gw-dock-title">${esc(title)}</span>
        <span class="gw-dock-sub">${esc(sub)}</span>
      </button>
      <button class="gw-icon-btn" data-action="open-settings" title="${esc(i18n.t("web.settings.title"))}" aria-label="${esc(i18n.t("common.action.settings"))}">⚙</button>
      <button class="gw-icon-btn" data-action="disable-pi" title="${esc(i18n.t("web.disable.tooltip"))}" aria-label="${esc(i18n.t("web.disable.tooltip"))}">✕</button>
    </div>
  `;
}

function renderDrawer(state: PiModeState, cluster: SubagentClusterSummary): string {
  const connLabel: Record<PiModeState["connectionState"], string> = {
    idle: "Idle",
    connecting: "Connecting",
    connected: "Live",
    reconnecting: "Reconnecting",
    error: "Offline",
    unauthorized: "Auth required",
  };

  const bannerHtml = renderConnectionBanner(state);
  const lanesHtml = renderLanesSection(state, cluster);

  const visibleCalls = state.showAllSessions || !cluster.focusedSessionId
    ? state.calls
    : state.calls.filter((c) => c.mcpSessionId === cluster.focusedSessionId);

  const callsHtml = visibleCalls.length === 0
    ? `<div class="gw-empty">${
        state.connectionState === "connected"
          ? "Connected — waiting for Gemini MCP tool calls."
          : "No tool calls to display yet."
      }</div>`
    : visibleCalls.map((call) => renderCallCard(call, state.selectedCallId === call.id)).join("");

  return `
    <aside class="gw-drawer" role="complementary" aria-label="Gemini Workspace Trace Drawer">
      <div class="gw-drawer-header">
        <div class="gw-drawer-title-wrap">
          <h2 class="gw-drawer-title">${esc(createI18n(normalizeLocale(typeof navigator !== "undefined" ? navigator.language : "en")).t("web.drawer.title"))}</h2>
          <span class="gw-status-chip ${state.connectionState}">${esc(connLabel[state.connectionState])}</span>
        </div>
        <div class="gw-drawer-actions">
          <button class="gw-icon-btn" data-action="refresh" title="Refresh snapshot" aria-label="Refresh">↻</button>
          <button class="gw-icon-btn" data-action="open-settings" title="Settings" aria-label="Settings">⚙</button>
          <button class="gw-icon-btn" data-action="close-drawer" title="Close drawer" aria-label="Close">✕</button>
        </div>
      </div>
      ${lanesHtml}
      <div class="gw-drawer-body">
        ${bannerHtml}
        ${callsHtml}
      </div>
    </aside>
  `;
}

function renderConnectionBanner(state: PiModeState): string {
  if (state.connectionState === "unauthorized") {
    return `
      <div class="gw-banner warn">
        <div class="gw-banner-title">Read-only Activity Token Required</div>
        <div class="gw-banner-desc">${esc(state.lastError ?? "Configure your server URL and activityReadToken in Settings.")}</div>
        <div class="gw-banner-actions">
          <button class="gw-pill-btn active" data-action="open-settings">Open Settings</button>
        </div>
      </div>
    `;
  }
  if (state.connectionState === "error" || state.connectionState === "reconnecting") {
    return `
      <div class="gw-banner err">
        <div class="gw-banner-title">${state.connectionState === "reconnecting" ? "Reconnecting to Gemini Workspace…" : "Connection Interrupted"}</div>
        <div class="gw-banner-desc">${esc(state.lastError ?? `Trying ${state.config.serverUrl}`)}</div>
        <div class="gw-banner-actions">
          <button class="gw-pill-btn" data-action="retry-connect">Retry now</button>
          <button class="gw-pill-btn" data-action="open-settings">Settings</button>
        </div>
      </div>
    `;
  }
  return "";
}

function renderLanesSection(state: PiModeState, cluster: SubagentClusterSummary): string {
  if (cluster.lanes.length === 0) return "";

  const followActive = !cluster.isPinned && !state.showAllSessions;
  const laneCards = cluster.lanes
    .slice(0, 12)
    .map((lane) => {
      const isFocused = !state.showAllSessions && cluster.focusedSessionId === lane.mcpSessionId;
      const isPinned = cluster.isPinned && cluster.focusedSessionId === lane.mcpSessionId;
      const dotClass = lane.status === "running"
        ? "running"
        : lane.status === "error"
          ? "error"
          : "connected";

      return `
        <button class="gw-lane-card ${isFocused ? "focused" : ""}" data-action="pin-session" data-session="${esc(lane.mcpSessionId)}">
          <div class="gw-lane-top">
            <span class="gw-lane-id"><span class="gw-dot ${dotClass}"></span>${esc(lane.shortId)}</span>
            ${isPinned ? `<span class="gw-lane-pin">Pinned</span>` : ""}
          </div>
          <div class="gw-lane-summary" title="${esc(lane.firstToolSummary)}">${esc(lane.firstToolSummary)}</div>
          <div class="gw-lane-meta">
            <span>${lane.callCount} call${lane.callCount === 1 ? "" : "s"}${lane.runningCount ? ` · ${lane.runningCount} run` : ""}${lane.errorCount ? ` · ${lane.errorCount} err` : ""}</span>
            <span>${esc(formatDuration(lane.elapsedMs))}</span>
          </div>
        </button>
      `;
    })
    .join("");

  const multiNote = cluster.concurrentCount > 1
    ? `<div class="gw-lanes-note">Showing ${cluster.concurrentCount} concurrent local MCP sessions (cloud subagents that call local tools).</div>`
    : "";

  return `
    <div class="gw-lanes-section">
      <div class="gw-lanes-toolbar">
        <span class="gw-section-label">Sessions (${cluster.lanes.length})</span>
        <div class="gw-lanes-controls">
          <button class="gw-pill-btn ${followActive ? "active" : ""}" data-action="follow-latest" title="Automatically follow the latest active session">Follow Latest</button>
          <button class="gw-pill-btn ${state.showAllSessions ? "active" : ""}" data-action="show-all" title="Show tool calls from all sessions">All</button>
        </div>
      </div>
      <div class="gw-lanes-strip">${laneCards}</div>
      ${multiNote}
    </div>
  `;
}

function renderCallCard(call: ActivityCallRecord, expanded: boolean): string {
  const statusClass = call.status === "running" ? "running" : call.isError ? "error" : "";
  const badgeClass = call.status === "running" ? "run" : call.isError ? "err" : "ok";
  const badgeText = call.status === "running" ? "RUN" : call.isError ? "ERR" : "OK";
  const hint = extractPrimaryArgHint(call.argsJson);
  const durationLabel = call.status === "running"
    ? `${formatDuration(Math.max(0, Date.now() - (Date.parse(call.createdAt) || Date.now())))}`
    : formatDuration(call.durationMs);
  const shortSession = formatShortSessionId(call.mcpSessionId);

  const detailHtml = expanded
    ? `
      <div class="gw-call-detail">
        <div class="gw-detail-hdr">
          <span>Arguments</span>
          <button class="gw-pill-btn" data-action="copy-text" data-copy="${esc(formatJsonPretty(call.argsJson))}">Copy</button>
        </div>
        <pre class="gw-pre">${esc(formatJsonPretty(call.argsJson))}</pre>
        <div class="gw-detail-hdr">
          <span>Output Preview</span>
          ${call.outputPreview ? `<button class="gw-pill-btn" data-action="copy-text" data-copy="${esc(call.outputPreview)}">Copy</button>` : ""}
        </div>
        <pre class="gw-pre">${esc(call.outputPreview || (call.status === "running" ? "(running…)" : "(empty)"))}</pre>
      </div>
    `
    : "";

  return `
    <div class="gw-call-card ${statusClass}">
      <button class="gw-call-head" data-action="toggle-call" data-call-id="${call.id}">
        <span class="gw-badge ${badgeClass}">${badgeText}</span>
        <span class="gw-call-info">
          <span class="gw-call-tool">${esc(call.tool)}</span>
          ${hint ? `<span class="gw-call-hint">${esc(hint)}</span>` : ""}
        </span>
        <span class="gw-call-meta">
          <div>${esc(durationLabel)}</div>
          <div>${esc(shortSession)}</div>
        </span>
      </button>
      ${detailHtml}
    </div>
  `;
}

function renderSettingsModal(config: PiModeConfig): string {
  return `
    <div class="gw-modal-backdrop" data-action="close-settings-backdrop">
      <form class="gw-modal" data-form="settings">
        <h3>${esc(createI18n(normalizeLocale(typeof navigator !== "undefined" ? navigator.language : "en")).t("web.settings.title"))}</h3>
        <div class="gw-field">
          <label for="gw-server-url">Gemini Workspace Server URL</label>
          <input id="gw-server-url" class="gw-input" name="serverUrl" type="url" value="${esc(config.serverUrl)}" placeholder="http://127.0.0.1:7676" required />
          <div class="gw-presets">
            <button type="button" class="gw-pill-btn" data-action="preset-url" data-url="http://127.0.0.1:7676">Prod :7676</button>
            <button type="button" class="gw-pill-btn" data-action="preset-url" data-url="http://127.0.0.1:7677">Dev :7677</button>
          </div>
        </div>
        <div class="gw-field">
          <label for="gw-read-token">Read-Only Activity Token</label>
          <input id="gw-read-token" class="gw-input" name="readToken" type="password" value="${esc(config.readToken)}" placeholder="activityReadToken from auth.json" autocomplete="off" />
        </div>
        <div class="gw-modal-footer">
          <button type="button" class="gw-btn-secondary" data-action="close-settings">Cancel</button>
          <button type="submit" class="gw-btn-primary">Save &amp; Connect</button>
        </div>
      </form>
    </div>
  `;
}

function bindOverlayEvents(
  container: HTMLElement,
  state: PiModeState,
  store: PiModeStore,
  stream: ActivityStreamClient,
  adapter: PlatformAdapter,
): void {
  container.querySelectorAll<HTMLElement>("[data-action]").forEach((el) => {
    el.addEventListener("click", (ev) => {
      const action = el.dataset.action;
      if (action === "close-settings-backdrop" && ev.target !== el) {
        return;
      }
      ev.stopPropagation();

      switch (action) {
        case "toggle-drawer": {
          const next = !state.config.drawerOpen;
          store.setDrawerOpen(next);
          void adapter.saveConfig({ drawerOpen: next });
          break;
        }
        case "close-drawer": {
          store.setDrawerOpen(false);
          void adapter.saveConfig({ drawerOpen: false });
          break;
        }
        case "open-settings": {
          store.setSettingsOpen(true);
          break;
        }
        case "close-settings":
        case "close-settings-backdrop": {
          store.setSettingsOpen(false);
          break;
        }
        case "disable-pi": {
          store.updateConfig({ enabled: false, drawerOpen: false });
          store.setSettingsOpen(false);
          void adapter.saveConfig({ enabled: false, drawerOpen: false });
          stream.stop();
          break;
        }
        case "refresh": {
          void stream.refreshSnapshot();
          break;
        }
        case "retry-connect": {
          stream.start();
          break;
        }
        case "follow-latest": {
          store.pinSession(null);
          void adapter.saveConfig({ pinnedSessionId: null });
          break;
        }
        case "show-all": {
          store.setShowAllSessions(true);
          break;
        }
        case "pin-session": {
          const session = el.dataset.session ?? null;
          const nextPin = state.config.pinnedSessionId === session && !state.showAllSessions ? null : session;
          store.pinSession(nextPin);
          void adapter.saveConfig({ pinnedSessionId: nextPin });
          break;
        }
        case "toggle-call": {
          const id = Number(el.dataset.callId);
          if (Number.isFinite(id)) {
            store.selectCall(id);
          }
          break;
        }
        case "copy-text": {
          const text = el.dataset.copy ?? "";
          void navigator.clipboard?.writeText(text).then(() => {
            el.textContent = "Copied";
            setTimeout(() => {
              el.textContent = "Copy";
            }, 1_200);
          });
          break;
        }
        case "preset-url": {
          const url = el.dataset.url;
          const input = container.querySelector<HTMLInputElement>("input[name=\"serverUrl\"]");
          if (url && input) {
            input.value = url;
          }
          break;
        }
      }
    });
  });

  const form = container.querySelector<HTMLFormElement>("form[data-form=\"settings\"]");
  form?.addEventListener("submit", (ev) => {
    ev.preventDefault();
    const data = new FormData(form);
    const serverUrl = normalizeServerUrl(String(data.get("serverUrl") ?? ""));
    const readToken = String(data.get("readToken") ?? "").trim();
    store.updateConfig({ serverUrl, readToken });
    store.setSettingsOpen(false);
    void adapter.saveConfig({ serverUrl, readToken });
    stream.start();
  });
}

function formatJsonPretty(raw: string): string {
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}

function esc(value: string): string {
  return value
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll("\"", "&quot;")
    .replaceAll("'", "&#39;");
}
