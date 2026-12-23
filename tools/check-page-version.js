#!/usr/bin/env node
// Phones only accept a Live Update page with a HIGHER build number, so a changed index.html with the
// same build never reaches them (PC-NEW-02). This check fails when that is forgotten, or when
// index.html, version.json and sw.js do not describe the same build.
//
// Usage: node tools/check-page-version.js                 check that the three files agree
//        node tools/check-page-version.js --base <commit>  also compare index.html with that commit
//        node tools/check-page-version.js --self-test      check the rules themselves
"use strict";

const fs = require("fs");
const path = require("path");
const { execFileSync } = require("child_process");

const root = path.resolve(__dirname, "..");
const lf = (s) => s.replace(/\r\n/g, "\n");
const num = (re, text) => { const m = text.match(re); return m ? Number(m[1]) : NaN; };
const pageBuild = (html) => num(/const APP_BUILD = "(\d+)"/, html);

function check({ page, versionJson, sw, basePage }) {
  const errors = [];
  const warnings = [];
  const build = pageBuild(page);
  const version = (page.match(/const APP_VERSION = "([^"]+)"/) || [])[1];
  const minNative = num(/<meta name="min-native-build" content="(\d+)"/, page);
  if (!Number.isInteger(build) || !version || !Number.isInteger(minNative)) {
    errors.push("index.html: APP_BUILD, APP_VERSION or min-native-build is missing");
    return { errors, warnings };
  }

  let v;
  try { v = JSON.parse(versionJson); } catch { v = null; }
  if (!v || !Number.isInteger(v.webBuild)) {
    errors.push("version.json: webBuild is missing or the file is not valid JSON");
  } else {
    if (v.webBuild > build) {
      errors.push(`version.json: webBuild ${v.webBuild} is higher than APP_BUILD ${build}, so phones would refuse the page`);
    } else if (v.webBuild < build) {
      // Allowed on purpose: this is the emergency pause described in README.md
      warnings.push(`version.json: webBuild ${v.webBuild} is lower than APP_BUILD ${build}. Live Update is PAUSED: phones will not get this page`);
    } else if (v.webVersion !== version) {
      errors.push(`version.json: webVersion ${v.webVersion} does not match APP_VERSION ${version}`);
    }
    if (v.minNativeBuild !== minNative) {
      errors.push(`version.json: minNativeBuild ${v.minNativeBuild} does not match min-native-build ${minNative} in index.html`);
    }
  }

  const cache = (sw.match(/const CACHE_NAME = "([^"]+)"/) || [])[1] || "";
  if (!cache.startsWith(`punjabi-calendar-v${build}-`)) {
    errors.push(`sw.js: CACHE_NAME "${cache}" must start with "punjabi-calendar-v${build}-"`);
  }

  if (basePage !== undefined && lf(basePage) !== lf(page)) {
    const before = pageBuild(basePage);
    if (!(build > before)) {
      errors.push(`index.html changed but APP_BUILD is ${build} (before: ${before}). Raise it, or phones keep the old page`);
    }
  }
  return { errors, warnings, build };
}

function selfTest() {
  const page = (build, extra = "", version = "1.7.1", min = 19) =>
    `<meta name="min-native-build" content="${min}" />const APP_VERSION = "${version}"; const APP_BUILD = "${build}";${extra}`;
  const json = (webBuild, webVersion = "1.7.1", minNativeBuild = 19) => JSON.stringify({ webBuild, webVersion, minNativeBuild });
  const sw = (build) => `const CACHE_NAME = "punjabi-calendar-v${build}-release";`;
  const good = { page: page(25), versionJson: json(25), sw: sw(25), basePage: page(24, "", "1.7.0") };
  const cases = [
    ["matching files with a higher build", {}, "ok"],
    ["no base commit given", { basePage: undefined }, "ok"],
    ["page not changed", { basePage: page(25) }, "ok"],
    ["only line endings changed", { page: page(25, "\n"), basePage: page(25, "\r\n") }, "ok"],
    ["page changed with the same build", { basePage: page(25, "old") }, "error"],
    ["page changed with a lower build", { basePage: page(26) }, "error"],
    ["webBuild higher than the page", { versionJson: json(26) }, "error"],
    ["webBuild lower than the page (emergency pause)", { versionJson: json(24) }, "warning"],
    ["other webVersion", { versionJson: json(25, "1.7.0") }, "error"],
    ["other minNativeBuild", { versionJson: json(25, "1.7.1", 20) }, "error"],
    ["broken version.json", { versionJson: "{" }, "error"],
    ["old service worker cache name", { sw: sw(24) }, "error"],
    ["cache name of build 250", { sw: sw(250) }, "error"],
    ["page without a build number", { page: "<html></html>" }, "error"],
  ];
  let failed = 0;
  for (const [name, change, want] of cases) {
    const r = check({ ...good, ...change });
    const got = r.errors.length ? "error" : r.warnings.length ? "warning" : "ok";
    if (got !== want) failed++;
    console.log(`${got === want ? "PASS" : "FAIL"}: ${name} -> ${got}`);
  }
  console.log(`${cases.length - failed}/${cases.length} self-tests passed`);
  return failed === 0;
}

if (process.argv.includes("--self-test")) {
  process.exitCode = selfTest() ? 0 : 1;
} else {
  const read = (f) => fs.readFileSync(path.join(root, f), "utf8");
  const i = process.argv.indexOf("--base");
  let basePage;
  if (i > 0) {
    const base = process.argv[i + 1];
    if (!base || base.startsWith("-")) throw new Error("--base needs a commit");
    basePage = execFileSync("git", ["show", `${base}:index.html`], { cwd: root, encoding: "utf8", maxBuffer: 64 * 1024 * 1024 });
  }
  const r = check({ page: read("index.html"), versionJson: read("version.json"), sw: read("sw.js"), basePage });
  r.warnings.forEach((w) => console.log(`::warning::${w}`));
  r.errors.forEach((e) => console.log(`::error::${e}`));
  if (r.errors.length) process.exitCode = 1;
  else console.log(`OK: index.html, version.json and sw.js are consistent for build ${r.build}`);
}
