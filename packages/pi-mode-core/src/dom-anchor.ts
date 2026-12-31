export const PI_MODE_HTML_CLASS = "gw-pi-mode";
export const PI_MODE_OVERLAY_ID = "gw-pi-mode-overlay-host";
export const PI_MODE_INLINE_ATTR = "data-gw-pi-inline-card";

/**
 * Multi-tier candidate selectors for locating the outer container of the latest
 * Gemini assistant response turn. We ONLY insert a sibling element outside the
 * turn wrapper (never mutating React/Angular internal children or the composer).
 */
const TURN_WRAPPER_SELECTORS = [
  "model-response",
  "[data-test-id=\"model-response\"]",
  ".conversation-container",
  "main .response-container",
];

export function detectGeminiTheme(): "light" | "dark" {
  const html = document.documentElement;
  const body = document.body;
  if (
    html.classList.contains("dark-theme")
    || body?.classList.contains("dark-theme")
    || html.getAttribute("data-theme") === "dark"
  ) {
    return "dark";
  }
  if (
    html.classList.contains("light-theme")
    || body?.classList.contains("light-theme")
  ) {
    return "light";
  }

  // Fallback: inspect computed background luminance if available
  try {
    if (body) {
      const bg = getComputedStyle(body).backgroundColor;
      const m = /rgba?\((\d+),\s*(\d+),\s*(\d+)/.exec(bg);
      if (m) {
        const lum = 0.2126 * Number(m[1]) + 0.7152 * Number(m[2]) + 0.0722 * Number(m[3]);
        return lum < 128 ? "dark" : "light";
      }
    }
  } catch {
    // Ignore computed style errors
  }

  return window.matchMedia?.("(prefers-color-scheme: dark)").matches ? "dark" : "light";
}

export function setPiModeRootFlag(enabled: boolean): void {
  document.documentElement.classList.toggle(PI_MODE_HTML_CLASS, enabled);
}

/**
 * Finds the outermost safe sibling anchor for the latest response turn.
 * Returns null if no unambiguous turn wrapper is present (caller falls back to
 * the fixed floating dock).
 */
export function findLatestTurnAnchor(): HTMLElement | null {
  for (const selector of TURN_WRAPPER_SELECTORS) {
    const nodes = document.querySelectorAll<HTMLElement>(selector);
    for (let i = nodes.length - 1; i >= 0; i -= 1) {
      const candidate = nodes[i];
      if (!candidate || !candidate.parentElement) continue;
      // Never anchor inside or adjacent to input/composer/dialog elements
      if (candidate.closest("form, [role=\"dialog\"], rich-textarea, .input-area-container")) {
        continue;
      }
      if (candidate.offsetHeight > 0 || candidate.getBoundingClientRect().height > 0) {
        return candidate;
      }
    }
  }
  return null;
}

export interface ShadowMount {
  host: HTMLDivElement;
  shadow: ShadowRoot;
  destroy(): void;
}

/**
 * Creates a plain div + open ShadowRoot (deliberately avoids customElements.define
 * so Chromium isolated-world content scripts work without MAIN world injection).
 */
export function createShadowHost(id?: string): ShadowMount {
  const host = document.createElement("div");
  if (id) host.id = id;
  const shadow = host.attachShadow({ mode: "open" });
  return {
    host,
    shadow,
    destroy() {
      host.remove();
    },
  };
}

export function removeAllInlineCards(): void {
  document.querySelectorAll(`[${PI_MODE_INLINE_ATTR}]`).forEach((el) => el.remove());
}
