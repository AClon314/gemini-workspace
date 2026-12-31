import { readFileSync } from "node:fs";
import { defineConfig, type Plugin } from "vite";

type PackageJson = {
  version: string;
  description: string;
};

const pkg = JSON.parse(
  readFileSync(new URL("./package.json", import.meta.url), "utf8"),
) as PackageJson;

const metadata = [
  "// ==UserScript==",
  "// @name         Gemini Workspace Pi Mode",
  "// @namespace    https://github.com/AClon314/gemini-workspace",
  `// @version      ${pkg.version}`,
  `// @description  ${pkg.description}`,
  "// @match        https://gemini.google.com/app*",
  "// @run-at       document-idle",
  "// @grant        GM_getValue",
  "// @grant        GM_setValue",
  "// @grant        GM_registerMenuCommand",
  "// @grant        GM_xmlhttpRequest",
  "// @connect      127.0.0.1",
  "// @connect      localhost",
  "// @noframes",
  "// ==/UserScript==",
].join("\n");

function metadataFile(): Plugin {
  return {
    name: "gemini-pi-mode-userscript-metadata",
    generateBundle(_options, bundle) {
      const userScript = bundle["gemini-pi-mode.user.js"];
      if (userScript?.type === "chunk" && !userScript.code.startsWith(metadata)) {
        userScript.code = `${metadata}\n${userScript.code}`;
      }

      this.emitFile({
        type: "asset",
        fileName: "gemini-pi-mode.meta.js",
        source: `${metadata}\n`,
      });
    },
  };
}

export default defineConfig({
  define: {
    __PI_MODE_VERSION__: JSON.stringify(pkg.version),
  },
  plugins: [metadataFile()],
  build: {
    lib: {
      entry: "src/main.ts",
      formats: ["iife"],
      name: "__geminiPiMode__",
      fileName: () => "gemini-pi-mode.user.js",
    },
    cssCodeSplit: false,
    assetsInlineLimit: 100 * 1024 * 1024,
    rollupOptions: {
      output: {
        banner: metadata,
      },
    },
  },
});
