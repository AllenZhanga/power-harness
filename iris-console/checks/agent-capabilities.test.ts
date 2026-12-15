import { test } from "node:test";
import assert from "node:assert/strict";
import { selectReference } from "../src/agent-capabilities.ts";

test("empty tools remain empty and the last tool can be removed", () => {
  assert.deepEqual(selectReference([], "lookup", false), []);
  assert.deepEqual(selectReference(["lookup"], "lookup", false), []);
});

test("version-pinned selections can be removed without changing other references", () => {
  assert.deepEqual(selectReference(["lookup@v1", "write"], "lookup", true), [
    "lookup@v1",
    "write",
  ]);
  assert.deepEqual(selectReference(["lookup@v1", "write"], "lookup", false), [
    "write",
  ]);
});
