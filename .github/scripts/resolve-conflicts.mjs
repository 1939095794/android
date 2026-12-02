#!/usr/bin/env node
/**
 * Resolve the recurring upstream-sync conflict in Android string resources.
 *
 * The WebDAV fork appends its own `webdav_*` entries just before `</resources>`
 * in `ui/src/main/res/values/strings.xml` and `values-zh-rCN/strings.xml`.
 * Upstream keeps appending unrelated entries at the very same spot, so every
 * sync produces a trivial "both sides added lines here" conflict.
 *
 * Both sides are purely additive, so the correct resolution is to keep *both*
 * blocks and drop the conflict markers. This script only resolves conflicts it
 * can prove are additive; anything else is left conflicted so the workflow
 * aborts and a human looks at it.
 *
 * Exit 0 -> every conflict resolved. Exit 1 -> something needs a human.
 */

import { execFileSync } from "node:child_process";
import { readFileSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";

// Script lives at <repo>/.github/scripts/resolve-conflicts.mjs, so the repo root
// is two directories up. Using an explicit cwd keeps this script working both in
// CI (where cwd is already the repo) and in local tests launched from anywhere.
const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");

const MARKER_START = "<<<<<<< ";
const MARKER_MID = "=======";
const MARKER_END = ">>>>>>> ";

/** Lines that are safe to duplicate when both sides only appended content. */
const ADDITIVE_PREFIXES = [
  "<string",
  "<plurals",
  "</plurals",
  "<string-array",
  "</string-array",
];

function conflictedFiles() {
  const out = execFileSync("git", ["diff", "--name-only", "--diff-filter=U"], {
    encoding: "utf8",
    cwd: REPO_ROOT,
  });
  return out
    .split("\n")
    .map((line) => line.trim())
    .filter(Boolean);
}

function isResStrings(filePath) {
  const parts = filePath.split(/[\\/]/);
  return (
    path.basename(filePath).startsWith("strings") &&
    filePath.endsWith(".xml") &&
    parts.includes("res")
  );
}

function isAdditiveLine(line) {
  const trimmed = line.trim();
  if (trimmed === "") return true;
  if (trimmed === "</resources>") return true;
  return ADDITIVE_PREFIXES.some((prefix) => trimmed.startsWith(prefix));
}

/**
 * Keep both sides of every conflict hunk.
 * Returns false (without writing) if any hunk is not provably additive.
 */
function resolveAdditiveOnly(filePath) {
  const absolutePath = path.isAbsolute(filePath) ? filePath : path.join(REPO_ROOT, filePath);
  const lines = readFileSync(absolutePath, "utf8").split(/(?<=\n)/);
  const out = [];
  let index = 0;
  let sawConflict = false;

  while (index < lines.length) {
    const line = lines[index];
    if (!line.startsWith(MARKER_START)) {
      out.push(line);
      index += 1;
      continue;
    }

    sawConflict = true;
    index += 1;
    const ours = [];
    while (index < lines.length && !lines[index].startsWith(MARKER_MID)) {
      ours.push(lines[index]);
      index += 1;
    }
    if (index >= lines.length) return false;
    index += 1; // skip =======

    const theirs = [];
    while (index < lines.length && !lines[index].startsWith(MARKER_END)) {
      theirs.push(lines[index]);
      index += 1;
    }
    if (index >= lines.length) return false;
    index += 1; // skip >>>>>>>

    // Additive means neither side removed anything. An empty side is a deletion,
    // which must never be silently dropped.
    if (ours.length === 0 || theirs.length === 0) return false;
    if (!ours.every(isAdditiveLine) || !theirs.every(isAdditiveLine)) return false;

    out.push(...ours, ...theirs);
  }

  if (!sawConflict) return false;

  const merged = out.join("");
  if (merged.includes(MARKER_START.trim()) || merged.includes(MARKER_END.trim())) {
    return false;
  }

  writeFileSync(absolutePath, merged, "utf8");
  return true;
}

function main() {
  const files = conflictedFiles();
  if (files.length === 0) {
    console.log("no conflicted files");
    return 1;
  }

  const unresolved = [];
  for (const filePath of files) {
    if (isResStrings(filePath) && resolveAdditiveOnly(filePath)) {
      console.log(`resolved (kept both sides): ${filePath}`);
    } else {
      console.log(`needs human: ${filePath}`);
      unresolved.push(filePath);
    }
  }

  if (unresolved.length > 0) {
    console.log(`${unresolved.length} file(s) still conflicted`);
    return 1;
  }

  console.log("all conflicts resolved");
  return 0;
}

process.exit(main());
