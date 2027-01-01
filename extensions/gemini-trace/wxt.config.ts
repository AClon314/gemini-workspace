import { defineConfig } from "wxt";

export default defineConfig({
  srcDir: "src",
  manifest: ({ browser }) => ({
    name: "Gemini Space Gemini Trace",
    version: "0.1.0",
    description: "Real-time MCP tool call & subagent trace overlay for Google Gemini Web.",
    permissions: browser === "firefox" ? ["storage"] : ["storage", "offscreen"],
    host_permissions: [
      "http://127.0.0.1:7676/*",
      "http://127.0.0.1:7677/*",
    ],
    action: {
      default_title: "Gemini Space Gemini Trace",
    },
    ...(browser === "firefox"
      ? {
          browser_specific_settings: {
            gecko: {
              id: "gemini-trace@gemini-space.local",
              data_collection_permissions: {
                required: ["none"],
              },
            },
          },
        }
      : {}),
  }),
});
