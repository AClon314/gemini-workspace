import assert from "node:assert/strict";
import { existsSync, linkSync, mkdtempSync, mkdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { estimateTokens } from "./activity-store.js";
import { buildServerInstructions } from "./agy-bridge.js";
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
      assert.match(wsSection, /…\[truncated; call read_file\(".*"\) for full text\]$/);
    }
    const totalTokens = estimateTokens(["Base prompt", ...inlineSections].join("\n\n"));
    assert.ok(totalTokens <= 200, `Expected total tokens to stay near budget, got ${totalTokens}`);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("buildServerInstructions auto-seeds ~/.gemini-space/AGENTS.md, renders template vars, and appends AGENTS.md layers", () => {
  const root = mkdtempSync(join(tmpdir(), "gemini-space-base-instr-test-"));
  try {
    const fakeHome = join(root, "home");
    const globalDir = join(fakeHome, ".agents");
    const wsDir = join(root, "workspace");
    mkdirSync(globalDir, { recursive: true });
    mkdirSync(wsDir, { recursive: true });
    writeFileSync(join(globalDir, "AGENTS.md"), "Fedora workstation details.");
    writeFileSync(join(wsDir, "AGENTS.md"), "Workspace specific notes.");

    const seededFile = join(fakeHome, ".gemini-space", "AGENTS.md");
    assert.equal(existsSync(seededFile), false);

    // 1. First build auto-seeds ~/.gemini-space/AGENTS.md and renders template placeholders
    const initial = buildServerInstructions(45_000, {
      hostLabel: "MY-DEV-BOX",
      codeModeEnabled: true,
      agents: {
        baseFile: "~/.gemini-space/AGENTS.md",
        homeDir: fakeHome,
        fallbackWorkspace: wsDir,
        globalAgentsMode: "inline",
        workspaceAgentsMode: "link",
      },
    });
    assert.equal(existsSync(seededFile), true);
    assert.match(readFileSync(seededFile, "utf8"), /\{\{hostLabel\}\}/);
    assert.match(initial, /Host: "MY-DEV-BOX"/);
    assert.match(initial, /waits <= 45s/);
    assert.match(initial, /Fedora workstation details\./);
    assert.match(initial, /workspace\/AGENTS\.md/);

    // 2. Editing ~/.gemini-space/AGENTS.md replaces the static base prompt while preserving appended AGENTS.md layers
    writeFileSync(
      seededFile,
      "Custom base prompt for {{hostLabel}} (hold {{holdSeconds}}s).\n",
      "utf8",
    );
    const customized = buildServerInstructions(30_000, {
      hostLabel: "MY-DEV-BOX",
      codeModeEnabled: true,
      agents: {
        baseFile: "~/.gemini-space/AGENTS.md",
        homeDir: fakeHome,
        fallbackWorkspace: wsDir,
        globalAgentsMode: "inline",
        workspaceAgentsMode: "link",
      },
    });
    assert.match(customized, /^Custom base prompt for MY-DEV-BOX \(hold 30s\)\./);
    assert.match(customized, /Fedora workstation details\./);
    assert.match(customized, /workspace\/AGENTS\.md/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("buildAgentsSections deduplicates AGENTS.md by symlink, hardlink, and content hash", () => {
  const root = mkdtempSync(join(tmpdir(), "gemini-space-agents-dedup-test-"));
  try {
    const fakeHome = join(root, "home");
    const globalDir = join(fakeHome, ".agents");
    const projectSymlink = join(fakeHome, "proj-sym");
    const projectHardlink = join(fakeHome, "proj-hard");
    const projectCopy = join(fakeHome, "proj-copy");
    const projectUnique = join(fakeHome, "proj-unique");
    mkdirSync(globalDir, { recursive: true });
    mkdirSync(projectSymlink, { recursive: true });
    mkdirSync(projectHardlink, { recursive: true });
    mkdirSync(projectCopy, { recursive: true });
    mkdirSync(projectUnique, { recursive: true });

    const globalFile = join(globalDir, "AGENTS.md");
    writeFileSync(globalFile, "Shared host rules.\n");

    // 1. Symlink at ~/AGENTS.md -> ~/.agents/AGENTS.md
    symlinkSync(globalFile, join(fakeHome, "AGENTS.md"));
    // 2. Hardlink inside proj-hard/AGENTS.md -> ~/.agents/AGENTS.md
    linkSync(globalFile, join(projectHardlink, "AGENTS.md"));
    // 3. Direct copy (with CRLF & trailing spaces) inside proj-copy/AGENTS.md
    writeFileSync(join(projectCopy, "AGENTS.md"), "Shared host rules.\r\n  ");
    // 4. Unique workspace file inside proj-unique/AGENTS.md
    writeFileSync(join(projectUnique, "AGENTS.md"), "Unique project instructions.");
    // 5. Duplicate copy of unique file inside proj-sym/AGENTS.md
    writeFileSync(join(projectSymlink, "AGENTS.md"), "Unique project instructions.\n");

    const sections = buildAgentsSections("Base prompt", {
      maxTokens: 600,
      globalAgentsMode: "inline",
      workspaceAgentsMode: "link",
      workspaceAgentsPaths: [projectUnique, projectSymlink, projectHardlink, projectCopy],
      fallbackWorkspace: fakeHome,
      homeDir: fakeHome,
    });

    assert.equal(sections.length, 2);
    assert.match(sections[0]!, /Shared host rules\./);
    // Only proj-unique/AGENTS.md should survive; symlink (~/AGENTS.md), hardlink (proj-hard),
    // copied global (proj-copy), and copied unique (proj-sym) are all deduplicated.
    assert.match(sections[1]!, /proj-unique\/AGENTS\.md/);
    assert.doesNotMatch(sections[1]!, /home\/AGENTS\.md/);
    assert.doesNotMatch(sections[1]!, /proj-hard\/AGENTS\.md/);
    assert.doesNotMatch(sections[1]!, /proj-copy\/AGENTS\.md/);
    assert.doesNotMatch(sections[1]!, /proj-sym\/AGENTS\.md/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
