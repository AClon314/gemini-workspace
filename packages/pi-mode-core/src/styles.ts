export const PI_MODE_OVERLAY_STYLES = /* css */ `
:host {
  all: initial;
  --gw-font: 'Google Sans', 'Google Sans Text', system-ui, -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
  --gw-mono: 'Google Sans Mono', ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;

  /* Light theme tokens (Gemini tonal palette) */
  --gw-surface: #ffffff;
  --gw-surface-tonal: #f0f4f9;
  --gw-surface-hover: #e4eaf3;
  --gw-surface-card: #f8fafd;
  --gw-border: #dde3ea;
  --gw-border-strong: #c4c7c5;
  --gw-text: #1f1f1f;
  --gw-text-muted: #5f6368;
  --gw-accent: #0b57d0;
  --gw-accent-soft: #d3e3fd;
  --gw-accent-text: #041e49;
  --gw-ok: #146c2e;
  --gw-ok-soft: #e6f4ea;
  --gw-err: #b3261e;
  --gw-err-soft: #fce8e6;
  --gw-warn: #b06000;
  --gw-warn-soft: #fef7e0;
  --gw-code-bg: #f1f3f4;
  --gw-shadow: 0 2px 10px rgba(0, 0, 0, 0.08), 0 1px 3px rgba(0, 0, 0, 0.06);
  --gw-shadow-lg: 0 8px 28px rgba(0, 0, 0, 0.14), 0 2px 6px rgba(0, 0, 0, 0.08);

  font-family: var(--gw-font);
  color: var(--gw-text);
  font-size: 13px;
  line-height: 1.45;
  box-sizing: border-box;
}

:host([data-theme="dark"]) {
  --gw-surface: #1e1f20;
  --gw-surface-tonal: #282a2c;
  --gw-surface-hover: #333537;
  --gw-surface-card: #242628;
  --gw-border: #3c4043;
  --gw-border-strong: #5f6368;
  --gw-text: #e3e3e3;
  --gw-text-muted: #9aa0a6;
  --gw-accent: #a8c7fa;
  --gw-accent-soft: #0842a0;
  --gw-accent-text: #d3e3fd;
  --gw-ok: #6dd58c;
  --gw-ok-soft: #133822;
  --gw-err: #f2b8b5;
  --gw-err-soft: #4c1b18;
  --gw-warn: #fdd663;
  --gw-warn-soft: #423310;
  --gw-code-bg: #131314;
  --gw-shadow: 0 2px 12px rgba(0, 0, 0, 0.35), 0 1px 3px rgba(0, 0, 0, 0.25);
  --gw-shadow-lg: 0 12px 36px rgba(0, 0, 0, 0.52), 0 2px 8px rgba(0, 0, 0, 0.32);
}

*, *::before, *::after {
  box-sizing: border-box;
}

button {
  font-family: var(--gw-font);
  cursor: pointer;
  border: none;
  background: transparent;
  color: inherit;
}

/* Floating status dock */
.gw-dock {
  position: fixed;
  right: 18px;
  bottom: 18px;
  z-index: 2147483000;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 10px 7px 12px;
  background: var(--gw-surface);
  border: 1px solid var(--gw-border);
  border-radius: 9999px;
  box-shadow: var(--gw-shadow);
  max-width: min(460px, calc(100vw - 36px));
  transition: background 150ms ease, border-color 150ms ease, transform 150ms ease;
}

.gw-dock:hover {
  border-color: var(--gw-border-strong);
}

.gw-dot {
  width: 8px;
  height: 8px;
  border-radius: 9999px;
  flex: none;
  background: var(--gw-text-muted);
}

.gw-dot.connected { background: var(--gw-ok); }
.gw-dot.running {
  background: var(--gw-accent);
  box-shadow: 0 0 0 0 rgba(11, 87, 208, 0.45);
  animation: gw-pulse 1.5s infinite;
}
.gw-dot.reconnecting, .gw-dot.connecting { background: var(--gw-warn); }
.gw-dot.error, .gw-dot.unauthorized { background: var(--gw-err); }

@keyframes gw-pulse {
  0% { box-shadow: 0 0 0 0 rgba(11, 87, 208, 0.45); }
  70% { box-shadow: 0 0 0 7px rgba(11, 87, 208, 0); }
  100% { box-shadow: 0 0 0 0 rgba(11, 87, 208, 0); }
}

.gw-dock-main {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding: 2px 4px;
  border-radius: 9999px;
  text-align: left;
}

.gw-dock-title {
  font-weight: 600;
  font-size: 12.5px;
  white-space: nowrap;
}

.gw-dock-sub {
  font-size: 12px;
  color: var(--gw-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 210px;
  font-family: var(--gw-mono);
}

.gw-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 9999px;
  color: var(--gw-text-muted);
  transition: background 120ms ease, color 120ms ease;
  flex: none;
  font-size: 13px;
}

.gw-icon-btn:hover {
  background: var(--gw-surface-tonal);
  color: var(--gw-text);
}

.gw-pill-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 10px;
  border-radius: 9999px;
  font-size: 12px;
  font-weight: 500;
  background: var(--gw-surface-tonal);
  color: var(--gw-text);
  transition: background 120ms ease;
  white-space: nowrap;
}

.gw-pill-btn:hover {
  background: var(--gw-surface-hover);
}

.gw-pill-btn.active {
  background: var(--gw-accent-soft);
  color: var(--gw-accent-text);
}

/* Trace Drawer */
.gw-drawer {
  position: fixed;
  top: 14px;
  right: 14px;
  bottom: 70px;
  width: min(440px, calc(100vw - 28px));
  z-index: 2147483001;
  background: var(--gw-surface);
  border: 1px solid var(--gw-border);
  border-radius: 20px;
  box-shadow: var(--gw-shadow-lg);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.gw-drawer-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 13px 16px;
  border-bottom: 1px solid var(--gw-border);
  background: var(--gw-surface-card);
}

.gw-drawer-title-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.gw-drawer-title {
  font-size: 14px;
  font-weight: 600;
  margin: 0;
}

.gw-status-chip {
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 9999px;
  background: var(--gw-surface-tonal);
  color: var(--gw-text-muted);
}

.gw-status-chip.connected { background: var(--gw-ok-soft); color: var(--gw-ok); }
.gw-status-chip.reconnecting, .gw-status-chip.connecting { background: var(--gw-warn-soft); color: var(--gw-warn); }
.gw-status-chip.error, .gw-status-chip.unauthorized { background: var(--gw-err-soft); color: var(--gw-err); }

.gw-drawer-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

/* Subagent Lanes section */
.gw-lanes-section {
  padding: 10px 14px;
  border-bottom: 1px solid var(--gw-border);
  background: var(--gw-surface);
}

.gw-lanes-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}

.gw-section-label {
  font-size: 11px;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.04em;
  color: var(--gw-text-muted);
}

.gw-lanes-controls {
  display: flex;
  align-items: center;
  gap: 6px;
}

.gw-lanes-strip {
  display: flex;
  gap: 8px;
  overflow-x: auto;
  padding-bottom: 4px;
  scrollbar-width: thin;
}

.gw-lane-card {
  flex: 0 0 auto;
  width: 196px;
  padding: 9px 11px;
  border-radius: 14px;
  border: 1px solid var(--gw-border);
  background: var(--gw-surface-card);
  text-align: left;
  display: flex;
  flex-direction: column;
  gap: 4px;
  transition: border-color 120ms ease, background 120ms ease;
}

.gw-lane-card:hover {
  background: var(--gw-surface-tonal);
}

.gw-lane-card.focused {
  border-color: var(--gw-accent);
  background: var(--gw-surface-tonal);
}

.gw-lane-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.gw-lane-id {
  font-family: var(--gw-mono);
  font-size: 12px;
  font-weight: 600;
  display: flex;
  align-items: center;
  gap: 6px;
}

.gw-lane-pin {
  font-size: 10.5px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 9999px;
  background: var(--gw-accent-soft);
  color: var(--gw-accent-text);
}

.gw-lane-summary {
  font-size: 11.5px;
  color: var(--gw-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  font-family: var(--gw-mono);
}

.gw-lane-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11px;
  color: var(--gw-text-muted);
}

.gw-lanes-note {
  margin-top: 6px;
  font-size: 11px;
  color: var(--gw-text-muted);
}

/* Calls list */
.gw-drawer-body {
  flex: 1 1 auto;
  overflow-y: auto;
  padding: 10px 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.gw-call-card {
  border: 1px solid var(--gw-border);
  border-radius: 14px;
  background: var(--gw-surface-card);
  overflow: hidden;
}

.gw-call-card.running {
  border-color: var(--gw-accent);
}

.gw-call-card.error {
  border-color: var(--gw-err);
}

.gw-call-head {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  text-align: left;
  transition: background 120ms ease;
}

.gw-call-head:hover {
  background: var(--gw-surface-tonal);
}

.gw-badge {
  font-size: 10px;
  font-weight: 700;
  padding: 2px 6px;
  border-radius: 6px;
  letter-spacing: 0.03em;
  flex: none;
}

.gw-badge.run { background: var(--gw-accent-soft); color: var(--gw-accent-text); }
.gw-badge.ok { background: var(--gw-ok-soft); color: var(--gw-ok); }
.gw-badge.err { background: var(--gw-err-soft); color: var(--gw-err); }

.gw-call-info {
  min-width: 0;
  flex: 1 1 auto;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.gw-call-tool {
  font-family: var(--gw-mono);
  font-size: 12.5px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.gw-call-hint {
  font-family: var(--gw-mono);
  font-size: 11px;
  color: var(--gw-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.gw-call-meta {
  font-size: 11px;
  color: var(--gw-text-muted);
  white-space: nowrap;
  text-align: right;
  flex: none;
}

.gw-call-detail {
  padding: 10px 12px 12px;
  border-top: 1px solid var(--gw-border);
  background: var(--gw-surface);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.gw-detail-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11px;
  font-weight: 600;
  color: var(--gw-text-muted);
  text-transform: uppercase;
  letter-spacing: 0.04em;
}

.gw-pre {
  margin: 0;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--gw-code-bg);
  font-family: var(--gw-mono);
  font-size: 11.5px;
  line-height: 1.45;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 220px;
  overflow: auto;
  color: var(--gw-text);
}

/* Empty & banner states */
.gw-banner {
  padding: 12px 14px;
  border-radius: 14px;
  background: var(--gw-surface-tonal);
  border: 1px solid var(--gw-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.gw-banner.warn {
  background: var(--gw-warn-soft);
  border-color: var(--gw-warn);
}

.gw-banner.err {
  background: var(--gw-err-soft);
  border-color: var(--gw-err);
}

.gw-banner-title {
  font-weight: 600;
  font-size: 12.5px;
}

.gw-banner-desc {
  font-size: 12px;
  color: var(--gw-text-muted);
}

.gw-banner-actions {
  display: flex;
  gap: 8px;
}

.gw-empty {
  padding: 28px 16px;
  text-align: center;
  color: var(--gw-text-muted);
  font-size: 12.5px;
}

/* Settings Modal */
.gw-modal-backdrop {
  position: fixed;
  inset: 0;
  z-index: 2147483002;
  background: rgba(0, 0, 0, 0.36);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 16px;
}

.gw-modal {
  width: min(400px, 100%);
  background: var(--gw-surface);
  border: 1px solid var(--gw-border);
  border-radius: 20px;
  box-shadow: var(--gw-shadow-lg);
  padding: 18px 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.gw-modal h3 {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
}

.gw-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.gw-field label {
  font-size: 12px;
  font-weight: 500;
  color: var(--gw-text-muted);
}

.gw-input {
  width: 100%;
  padding: 9px 12px;
  border-radius: 10px;
  border: 1px solid var(--gw-border);
  background: var(--gw-surface-card);
  color: var(--gw-text);
  font-family: var(--gw-mono);
  font-size: 12.5px;
  outline: none;
}

.gw-input:focus {
  border-color: var(--gw-accent);
}

.gw-presets {
  display: flex;
  gap: 6px;
  margin-top: 2px;
}

.gw-modal-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 4px;
}

.gw-btn-primary {
  padding: 7px 16px;
  border-radius: 9999px;
  font-size: 12.5px;
  font-weight: 600;
  background: var(--gw-accent);
  color: #ffffff;
}

:host([data-theme="dark"]) .gw-btn-primary {
  color: #062e6f;
}

.gw-btn-secondary {
  padding: 7px 14px;
  border-radius: 9999px;
  font-size: 12.5px;
  font-weight: 500;
  background: var(--gw-surface-tonal);
  color: var(--gw-text);
}
`;

export const PI_MODE_INLINE_CARD_STYLES = /* css */ `
:host {
  all: initial;
  display: block;
  margin: 10px 0 6px;
  --gw-font: 'Google Sans', 'Google Sans Text', system-ui, -apple-system, sans-serif;
  --gw-mono: 'Google Sans Mono', ui-monospace, SFMono-Regular, Menlo, monospace;
  --gw-surface: #f0f4f9;
  --gw-surface-hover: #e4eaf3;
  --gw-border: #dde3ea;
  --gw-text: #1f1f1f;
  --gw-text-muted: #5f6368;
  --gw-accent: #0b57d0;
  --gw-accent-soft: #d3e3fd;
  --gw-accent-text: #041e49;
  --gw-ok: #146c2e;
  --gw-ok-soft: #e6f4ea;
  --gw-err: #b3261e;
  --gw-err-soft: #fce8e6;
  font-family: var(--gw-font);
  color: var(--gw-text);
  font-size: 12.5px;
}

:host([data-theme="dark"]) {
  --gw-surface: #282a2c;
  --gw-surface-hover: #333537;
  --gw-border: #3c4043;
  --gw-text: #e3e3e3;
  --gw-text-muted: #9aa0a6;
  --gw-accent: #a8c7fa;
  --gw-accent-soft: #0842a0;
  --gw-accent-text: #d3e3fd;
  --gw-ok: #6dd58c;
  --gw-ok-soft: #133822;
  --gw-err: #f2b8b5;
  --gw-err-soft: #4c1b18;
}

*, *::before, *::after { box-sizing: border-box; }

.gw-inline-card {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 12px;
  border-radius: 16px;
  background: var(--gw-surface);
  border: 1px solid var(--gw-border);
  max-width: 760px;
}

.gw-inline-label {
  font-weight: 600;
  font-size: 12px;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.gw-dot {
  width: 7px;
  height: 7px;
  border-radius: 9999px;
  background: var(--gw-ok);
}

.gw-dot.running {
  background: var(--gw-accent);
  animation: gw-inline-pulse 1.5s infinite;
}

.gw-dot.error {
  background: var(--gw-err);
}

@keyframes gw-inline-pulse {
  0% { box-shadow: 0 0 0 0 rgba(11, 87, 208, 0.45); }
  70% { box-shadow: 0 0 0 6px rgba(11, 87, 208, 0); }
  100% { box-shadow: 0 0 0 0 rgba(11, 87, 208, 0); }
}

.gw-inline-chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  flex: 1 1 auto;
  min-width: 0;
}

.gw-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 9px;
  border-radius: 9999px;
  font-family: var(--gw-mono);
  font-size: 11.5px;
  background: var(--gw-surface-hover);
  color: var(--gw-text);
  border: none;
  cursor: pointer;
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.gw-chip.running {
  background: var(--gw-accent-soft);
  color: var(--gw-accent-text);
}

.gw-chip.error {
  background: var(--gw-err-soft);
  color: var(--gw-err);
}

.gw-open-btn {
  margin-left: auto;
  padding: 4px 10px;
  border-radius: 9999px;
  border: none;
  background: var(--gw-accent-soft);
  color: var(--gw-accent-text);
  font-family: var(--gw-font);
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
`;
