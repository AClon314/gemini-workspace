import { defineConfig } from "wxt";

export default defineConfig({
  srcDir: "src",
  manifest: ({ browser }) => ({
    name: "Gemini Workspace Pi Mode",
    version: "0.1.0",
    description: "Real-time MCP tool call & subagent trace overlay for Google Gemini Web.",
    permissions: browser === "firefox" ? ["storage"] : ["storage", "offscreen"],
    host_permissions: [
      "http://127.0.0.1:7676/*",
      "http://127.0.0.1:7677/*",
    ],
    action: {
      default_title: "Gemini Workspace Pi Mode",
    },
    ...(browser === "firefox"
      ? {
          browser_specific_settings: {
            gecko: {
              id: "gemini-pi-mode@gemini-workspace.local",
              data_collection_permissions: {
                required: ["none"],
              },
            },
          },
        }
      : {}),
  }),
});
