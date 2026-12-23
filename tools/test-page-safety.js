#!/usr/bin/env node
// Regression tests for restoring a backup (PC-NEW-07) and for a refused update APK (PC-NEW-08).
// They run the real functions from index.html.
// Usage: node tools/test-page-safety.js [other-index.html]
"use strict";

const assert = require("assert");
const fs = require("fs");
const path = require("path");
const vm = require("vm");

const file = process.argv[2] || path.join(__dirname, "..", "index.html");
const html = fs.readFileSync(file, "utf8").replace(/\r\n/g, "\n");

function slice(start, end) {
  const a = html.indexOf(start);
  const b = html.indexOf(end, a);
  assert.ok(a >= 0 && b > a, `Not found in index.html: ${start}`);
  return html.slice(a, b + end.length);
}

// ---------- Backup restore ----------
const STORAGE_KEY = "punjabi_calendar_notes_v1";
const backupCode = [
  slice("  // === Storage ===", "\n  let notesMap = loadNotes();"),
  slice("  function parseDateKey(key) {", "}\n"),
  slice("  function isValidDateKey(key) {", "\n  }\n"),
  // applyBackupText and pickBackupFile, together with the limits written just before them
  slice("  window.__onNativeTextSaveResult = ", "\n  window.__onNativeFilePicked = ").replace(/window\.__onNativeFilePicked = $/, "")
].join("\n");

function page(savedNotes) {
  const store = new Map();
  if (savedNotes) store.set(STORAGE_KEY, JSON.stringify(savedNotes));
  const box = {
    toasts: [],
    failSave: false,
    LANG_LIST: ["pa", "en"], LANG_KEY: "lang", GLOW_THEMES: [], TEXT_SIZES: [], TEXT_SIZE_KEY: "ts", REMINDERS_KEY: "rem",
    textSize: 1, reminderSettings: {},
    state: { lang: "pa" },
    t: (pa, en) => en,
    showToast: (m) => box.toasts.push(m),
    noteSaveFailedMsg: () => "save failed",
    nativeHas: () => false,
    applyTextSize() {}, readReminderSettings: () => ({}), applyTheme() {}, renderAll() {}, scheduleNativeSync() {}
  };
  box.window = {
    localStorage: {
      getItem: (k) => (store.has(k) ? store.get(k) : null),
      setItem: (k, v) => { if (box.failSave) throw new Error("full"); store.set(k, String(v)); }
    }
  };
  vm.createContext(box);
  vm.runInContext(`${backupCode}\nthis.restore = applyBackupText; this.pick = pickBackupFile; this.notes = () => notesMap;`, box);
  // Runs the website's file picker with a file of the given size; true when the file is read
  box.pickFile = (size) => {
    let onChange, read = false;
    box.document = { createElement: () => ({ files: [{ size }], addEventListener: (ev, fn) => { onChange = fn; }, click() { onChange(); } }) };
    box.FileReader = class { readAsText() { read = true; } };
    box.pick();
    return read;
  };
  box.stored = () => store.get(STORAGE_KEY);
  box.count = () => Object.values(box.notes()).reduce((n, l) => n + l.length, 0);
  return box;
}

const DAY = "2026-12-23";
const MAX_CHARS = 2 * 1024 * 1024;
const list = (n, prefix = "note") => Array.from({ length: n }, (_, i) => ({ id: i + 1, text: `${prefix} ${i}` }));
const backup = (notes, settings) => JSON.stringify({ app: "punjabi-calendar", notes, settings });

// ---------- Update status ----------
const statusCode = slice("  window.__onNativeUpdateProgress = ", "\n  };\n") +
  html.slice(html.indexOf("  window.__onNativeUpdateProgress = ")).split("\n  };\n")[1] + "\n  };\n";
function updateDialog() {
  const els = { "btn-upd-now": { disabled: true, textContent: "" }, "btn-upd-browser": { style: { display: "none" } } };
  const box = { window: {}, messages: [], $: (id) => els[id], t: (pa, en) => en, setUpdateStatus: (m) => box.messages.push(m) };
  vm.createContext(box);
  vm.runInContext(statusCode, box);
  return {
    send(status) { box.window.__onNativeUpdateStatus(status); return box.messages[box.messages.length - 1]; },
    browserShown: () => els["btn-upd-browser"].style.display !== "none",
    canRetry: () => els["btn-upd-now"].disabled === false
  };
}

const tests = {
  "Normal backup restores notes and settings"() {
    const p = page({ [DAY]: [{ id: 1, text: "mine" }] });
    assert.strictEqual(p.restore(backup({ [DAY]: list(2), "2026-01-05": [{ text: "yearly", recur: "greg", gM: 0, gD: 5 }] }, { lang: "en" })), true);
    assert.deepStrictEqual(p.notes()[DAY].map((n) => n.text).join("|"), "mine|note 0|note 1");
    assert.strictEqual(p.notes()["2026-01-05"][0].recur, "greg");
    assert.strictEqual(p.state.lang, "en");
    assert.strictEqual(JSON.parse(p.stored())[DAY].length, 3);
    assert.match(p.toasts.pop(), /3 new notes/);
  },
  "Duplicates are skipped, in the file and against saved notes"() {
    const p = page({ [DAY]: [{ id: 1, text: "same" }] });
    assert.strictEqual(p.restore(backup({ [DAY]: [{ text: "same" }, { text: "new" }, { text: " new " }] })), true);
    assert.strictEqual(p.count(), 2);
  },
  "Damaged entries and wrong files are ignored safely"() {
    const p = page();
    assert.strictEqual(p.restore(backup({ "bad-key": list(1), "2026-02-30": list(1), __proto__x: list(1), [DAY]: [null, 5, {}, { text: " " }, { text: "ok" }] })), true);
    assert.strictEqual(p.count(), 1);
    for (const bad of ["", "{", "[]", "null", JSON.stringify({ app: "other", notes: {} })]) assert.strictEqual(p.restore(bad), false);
    assert.strictEqual(p.count(), 1);
  },
  "Exactly 5,000 notes in total are accepted"() {
    const p = page({ [DAY]: list(1000, "old") });
    assert.strictEqual(p.restore(backup({ [DAY]: list(4000) })), true);
    assert.strictEqual(p.count(), 5000);
  },
  "5,001 notes are refused and nothing is changed"() {
    const p = page({ [DAY]: list(1000, "old") });
    const before = p.stored();
    const mapBefore = JSON.stringify(p.notes());
    assert.strictEqual(p.restore(backup({ [DAY]: list(4001) }, { lang: "en" })), false);
    assert.strictEqual(p.stored(), before);
    assert.strictEqual(JSON.stringify(p.notes()), mapBefore);
    assert.strictEqual(p.state.lang, "pa");
    assert.match(p.toasts.pop(), /too many notes/i);
  },
  "Duplicates do not count towards the limit"() {
    const p = page({ [DAY]: list(5000) });
    assert.strictEqual(p.restore(backup({ [DAY]: list(5000) }, { lang: "en" })), true);
    assert.strictEqual(p.count(), 5000);
    assert.strictEqual(p.state.lang, "en");
  },
  "Too much text is refused, leaving notes and settings unchanged"() {
    const p = page({ [DAY]: list(2, "old") });
    const before = p.stored();
    assert.strictEqual(p.restore(backup({ [DAY]: list(3) }, { lang: "en" }) + " ".repeat(MAX_CHARS)), false);
    assert.strictEqual(p.stored(), before);
    assert.strictEqual(p.count(), 2);
    assert.strictEqual(p.state.lang, "pa");
    assert.match(p.toasts.pop(), /too large/i);
  },
  "A Gurmukhi backup exactly at the text limit can be picked and restored"() {
    const letters = "\u0A15".repeat(490);
    const notes = Array.from({ length: 3800 }, (_, i) => ({ id: i, text: letters + i }));
    const text = backup({ [DAY]: notes }, { lang: "en" });
    assert.ok(text.length > 0.9 * MAX_CHARS && text.length < MAX_CHARS);
    const full = text + " ".repeat(MAX_CHARS - text.length);
    const bytes = Buffer.byteLength(full, "utf8");
    assert.ok(bytes > 5 * 1024 * 1024, String(bytes));
    const p = page();
    assert.strictEqual(p.pickFile(bytes), true);
    assert.strictEqual(p.restore(full), true);
    assert.strictEqual(p.count(), 3800);
    const q = page({ [DAY]: list(1, "old") });
    assert.strictEqual(q.restore(full + " "), false);
    assert.strictEqual(q.count(), 1);
    assert.strictEqual(q.state.lang, "pa");
  },
  "The website file picker accepts up to 6 MB"() {
    const p = page();
    assert.strictEqual(p.pickFile(6 * 1024 * 1024), true);
    assert.strictEqual(p.pickFile(6 * 1024 * 1024 + 1), false);
    assert.match(p.toasts.pop(), /too large/i);
  },
  "The Android app uses the same limits"() {
    const java = fs.readFileSync(path.join(__dirname, "../android/app/src/main/java/com/punjabicalendar/app/MainActivity.java"), "utf8");
    assert.match(java, /int MAX_BACKUP_CHARS = 2 \* 1024 \* 1024;/);
    assert.match(java, /int MAX_PICKED_BYTES = 3 \* MAX_BACKUP_CHARS;/);
    assert.match(java, /content\.length\(\) > MAX_BACKUP_CHARS/);
    assert.match(java, /readAllUtf8\(in, MAX_PICKED_BYTES\)/);
  },
  "A failed save puts the old notes back"() {
    const p = page({ [DAY]: list(1, "old") });
    p.failSave = true;
    assert.strictEqual(p.restore(backup({ [DAY]: list(3) }, { lang: "en" })), false);
    assert.strictEqual(p.count(), 1);
    assert.strictEqual(p.state.lang, "pa");
  },
  "A refused APK never offers the browser download"() {
    const d = updateDialog();
    assert.match(d.send("bad_apk"), /safety check/i);
    assert.strictEqual(d.browserShown(), false);
    assert.strictEqual(d.canRetry(), true);
  },
  "A refused APK hides a browser button shown by an earlier failure"() {
    const d = updateDialog();
    d.send("download_failed");
    assert.strictEqual(d.browserShown(), true);
    d.send("bad_apk");
    assert.strictEqual(d.browserShown(), false);
  },
  "The browser stays hidden when a retry after a refused APK fails"() {
    for (const status of ["download_failed", "install_failed"]) {
      const d = updateDialog();
      d.send("bad_apk");
      d.send(status);
      assert.strictEqual(d.browserShown(), false, status);
      assert.strictEqual(d.canRetry(), true, status);
      d.send("bad_apk");
      d.send(status);
      assert.strictEqual(d.browserShown(), false, status);
    }
  },
  "Download and install failures still offer the browser"() {
    for (const status of ["download_failed", "install_failed"]) {
      const d = updateDialog();
      d.send(status);
      assert.strictEqual(d.browserShown(), true, status);
      assert.strictEqual(d.canRetry(), true, status);
    }
  }
};

let failed = 0;
for (const [name, run] of Object.entries(tests)) {
  try { run(); console.log(`PASS: ${name}`); } catch (e) { failed++; console.log(`FAIL: ${name}\n      ${String(e.message).split("\n")[0]}`); }
}
const total = Object.keys(tests).length;
console.log(`\nPage safety tests: ${total - failed}/${total} passed`);
process.exitCode = failed ? 1 : 0;
