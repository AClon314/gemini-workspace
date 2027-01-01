import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { estimateTokens } from "./activity-store.js";
import { buildAgentsSections, discoverHierarchicalAgentsFiles } from "./agents-context.js";

test("agents-context discovers hierarchical AGENTS.md and enforces equal-split token budget", () => {
  const root = mkdtempSync(join(tmpdir(), "gemini-space-agents-test-"));
  try {
    const fakeHome = join(root, "home");
    const globalDir = join(fakeHome, ".agents");
    const pathA = join(root, "pathA");
    const pathB = join(pathA, "pathB");
    const pathC = join(pathB, "pathC");
    mkdirSync(globalDir, { recursive: true });
    mkdirSync(pathC, { recursive: true });

    writeFileSync(join(globalDir, "AGENTS.md"), "Global host environment details.");
    writeFileSync(join(pathA, "AGENTS.md"), `Path A rules: ${"alpha ".repeat(120)}`);
    writeFileSync(join(pathB, "AGENTS.md"), `Path B rules: ${"beta ".repeat(120)}`);
    writeFileSync(join(pathC, "AGENTS.md"), `Path C rules: ${"gamma ".repeat(120)}`);

    // 1. Hierarchical discovery returns all 3 levels in shallow -> deep order
    const found = discoverHierarchicalAgentsFiles([pathC]);
    assert.deepEqual(
      found.map((f) => f.path),
      [join(pathA, "AGENTS.md"), join(pathB, "AGENTS.md"), join(pathC, "AGENTS.md")],
    );

    // 2. Default modes: global inline, workspace link
    const linkSections = buildAgentsSections("Base prompt", {
      maxTokens: 600,
      globalAgentsMode: "inline",
      workspaceAgentsMode: "link",
      workspaceAgentsPaths: [pathC],
      fallbackWorkspace: root,
      homeDir: fakeHome,
    });
    assert.equal(linkSections.length, 2);
    assert.match(linkSections[0]!, /Global host environment details\./);
    assert.match(linkSections[1]!, /pathA\/AGENTS\.md/);
    assert.match(linkSections[1]!, /pathB\/AGENTS\.md/);
    assert.match(linkSections[1]!, /pathC\/AGENTS\.md/);

    // 3. Inline workspace mode exceeding maxTokens splits remaining budget equally across all 3 files
    const inlineSections = buildAgentsSections("Base prompt", {
      maxTokens: 160,
      globalAgentsMode: "inline",
      workspaceAgentsMode: "inline",
      workspaceAgentsPaths: [pathC],
      fallbackWorkspace: root,
      homeDir: fakeHome,
    });
    assert.equal(inlineSections.length, 4); // 1 global + 3 workspace levels
    for (const wsSection of inlineSections.slice(1)) {
      assert.match(wsSection, /…\[truncated\]$/);
    }
    const totalTokens = estimateTokens(["Base prompt", ...inlineSections].join("\n\n"));
    assert.ok(totalTokens <= 200, `Expected total tokens to stay near budget, got ${totalTokens}`);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
