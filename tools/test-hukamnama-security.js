#!/usr/bin/env node
// Security regression tests for Hukamnama API parsing, input hardening, caching, fetch limits, and DOM rendering.
// Usage: node tools/test-hukamnama-security.js
"use strict";

const assert = require("assert");
const fs = require("fs");
const path = require("path");
const vm = require("vm");

const root = path.resolve(__dirname, "..");
const html = fs.readFileSync(path.join(root, "index.html"), "utf8");

// 1. Verify all <script> blocks compile cleanly
const scriptMatches = [...html.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/gi)];
assert.strictEqual(scriptMatches.length, 2, "Expected 2 inline <script> blocks in index.html");
scriptMatches.forEach((m, idx) => {
  new vm.Script(m[1], { filename: `index.html:script#${idx}` });
});

// 2. Verify CSP has not been weakened
const cspMatch = html.match(/<meta\s+http-equiv="Content-Security-Policy"\s+content="([^"]+)"/i);
assert.ok(cspMatch, "CSP meta tag must exist");
assert.ok(cspMatch[1].includes("default-src 'self'"), "CSP must retain default-src 'self'");
assert.ok(cspMatch[1].includes("object-src 'none'"), "CSP must retain object-src 'none'");
assert.ok(!cspMatch[1].includes("'unsafe-eval'"), "CSP must not contain 'unsafe-eval'");

// 3. Load the real Hukamnama functions from index.html into an isolated sandbox with mock DOM & storage
const mainScript = scriptMatches[1][1];
function extractSlice(startMarker, endMarker) {
  const a = mainScript.indexOf(startMarker);
  const b = mainScript.indexOf(endMarker, a);
  if (a < 0 || b < 0 || b <= a) throw new Error(`Could not extract slice: ${startMarker} .. ${endMarker}`);
  return mainScript.slice(a, b);
}

const dataAndAstroSlice = extractSlice("// === Data ===", "// === State ===");
const langSlice = extractSlice("// === Languages:", "// === Gurpurab history");
const v17Slice = extractSlice(
  "// === v1.7 Module:",
  "// === Keep \"today\" correct when the app stays open"
);

function createHarness(opts = {}) {
  const storage = new Map(Object.entries(opts.initialStorage || {}));
  const elements = new Map();
  const getEl = (id) => {
    if (!elements.has(id)) {
      elements.set(id, {
        id,
        innerHTML: "",
        textContent: "",
        value: "",
        hidden: false,
        dataset: {},
        attributes: {},
        listeners: {},
        classList: {
          _set: new Set(),
          add(...c) { c.forEach(x => this._set.add(x)); },
          remove(...c) { c.forEach(x => this._set.delete(x)); },
          toggle(c, force) {
            const on = force === undefined ? !this._set.has(c) : Boolean(force);
            if (on) this._set.add(c); else this._set.delete(c);
            return on;
          },
          contains(c) { return this._set.has(c); }
        },
        setAttribute(k, v) { this.attributes[k] = String(v); },
        getAttribute(k) { return this.attributes[k] || null; },
        addEventListener(ev, fn) { this.listeners[ev] = fn; },
        querySelector() { return null; },
        querySelectorAll() { return []; }
      });
    }
    return elements.get(id);
  };

  const sandbox = {
    console,
    Date,
    Math,
    Number,
    String,
    Boolean,
    Array,
    Object,
    Set,
    Map,
    RegExp,
    JSON,
    Intl,
    Uint8Array,
    TextDecoder,
    TextEncoder,
    parseInt,
    isFinite,
    NaN,
    Infinity,
    setTimeout: () => 1,
    clearTimeout: () => {},
    requestAnimationFrame: (fn) => fn(),
    fetch: opts.fetch || (async () => ({ ok: false })),
    todayY: 2026,
    todayM: 11,
    todayD: 22,
    todayNS: { nsYear: 558, nsMonthIdx: 9, nsDay: 7 },
    state: { lang: opts.lang || "pa", tab: "hukam", animOn: false },
    HUKAMNAMA_URL: "https://hs.sgpc.net/",
    $: getEl,
    t: (pa, en) => (sandbox.state.lang === "en" ? en : pa),
    isScriptLang: () => sandbox.state.lang === "hi" || sandbox.state.lang === "ur",
    L: (s) => ((sandbox.state.lang === "hi" || sandbox.state.lang === "ur") ? sandbox.convScript(s, sandbox.state.lang) : s),
    nativeHas: (fn) => Boolean(opts.androidApp && typeof opts.androidApp[fn] === "function"),
    nativeCall: (fn, ...args) => (opts.androidApp && typeof opts.androidApp[fn] === "function" ? opts.androidApp[fn](...args) : undefined),
    switchTab: (tabId, afterFn) => { sandbox.state.tab = tabId; if (afterFn) afterFn(); },
    openExternal: () => {},
    openShareModal: (...args) => { sandbox.__lastShareArgs = args; },
    copyText: (txt) => { sandbox.__lastCopied = txt; }
  };
  sandbox.window = {
    __pbGovOn: true,
    localStorage: {
      getItem: (k) => (storage.has(k) ? storage.get(k) : null),
      setItem: (k, v) => { storage.set(k, String(v)); }
    },
    AndroidApp: opts.androidApp || undefined
  };
  sandbox.document = {
    getElementById: getEl,
    documentElement: getEl("html")
  };

  vm.createContext(sandbox);
  vm.runInContext(
    `${dataAndAstroSlice}\n${langSlice}\n${v17Slice}\n` +
    `this.__api = {\n` +
    `  escapeHtml, convScript, parseHukamnamaJson, loadCachedHukamnama, readHukamResponseText,\n` +
    `  requestDailyHukamnama, renderHukamnamaPage, renderGurbaniVersesHtml, pickHukamMainQuote,\n` +
    `  HUKAM_MAX_RAW_CHARS, HUKAM_MAX_RAW_BYTES, HUKAM_MAX_VERSES,\n` +
    `  getHukamState: () => hukamState,\n` +
    `  setHukamData: (d) => { hukamState.data = d; }\n` +
    `};`,
    sandbox
  );
  return { sandbox, api: sandbox.__api, getEl, storage };
}

// Helper: parse every real HTML tag <...> in renderedHtml and verify:
// 1) Only known static template tags (div, span, button, svg, path, p) exist — zero injected tags!
// 2) Zero inline event-handler attributes (on*=) or javascript: URIs exist on any real HTML tag!
// 3) Zero stray unescaped '<' characters remain outside real tags!
const ALLOWED_TAGS = new Set(["div", "span", "button", "svg", "path", "p"]);
function assertNoInjectedMarkup(renderedHtml, contextLabel) {
  const tagRegex = /<\/?([a-zA-Z][a-zA-Z0-9-]*)\b([^>]*)>/g;
  let match;
  while ((match = tagRegex.exec(renderedHtml)) !== null) {
    const fullTag = match[0];
    const tagName = match[1].toLowerCase();
    const attrs = match[2] || "";
    assert.ok(
      ALLOWED_TAGS.has(tagName),
      `[${contextLabel}] Forbidden/injected HTML tag <${tagName}> found: ${fullTag}`
    );
    assert.strictEqual(
      /\bon[a-z]+\s*=/i.test(attrs),
      false,
      `[${contextLabel}] Inline event handler found in HTML tag: ${fullTag}`
    );
    assert.strictEqual(
      /javascript:/i.test(attrs),
      false,
      `[${contextLabel}] javascript: URI found in HTML tag: ${fullTag}`
    );
  }
  const stripped = renderedHtml.replace(tagRegex, "");
  assert.strictEqual(
    stripped.includes("<"),
    false,
    `[${contextLabel}] Unescaped '<' found in text content:\n${stripped}`
  );
}

// Simulates index.html's MutationObserver text-node script transliteration (convertTextNode):
// decodes HTML entities in text segments, runs convScript(text, lang, isGurbani), and re-encodes as text nodes,
// skipping [data-noconv] elements (such as .gb-arth-en).
function simulateDomScriptConversion(renderedHtml, api, lang) {
  if (lang !== "hi" && lang !== "ur") return renderedHtml;
  const decodeEntities = (s) => s
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&amp;/g, "&");
  const stack = [];
  return renderedHtml.replace(/(<\/?([a-zA-Z][a-zA-Z0-9-]*)\b([^>]*)>)|([^<]+)/g, (full, tag, tagName, attrs, text) => {
    if (tag) {
      const lower = tagName.toLowerCase();
      if (tag.startsWith("</")) {
        if (stack.length && stack[stack.length - 1].tag === lower) stack.pop();
      } else if (!tag.endsWith("/>")) {
        const prev = stack[stack.length - 1] || { noconv: false, gurbani: false };
        stack.push({
          tag: lower,
          noconv: prev.noconv || /\bdata-noconv\b/.test(attrs || ""),
          gurbani: prev.gurbani || /\bdata-gurbani\b/.test(attrs || "")
        });
      }
      return tag;
    }
    const top = stack[stack.length - 1] || { noconv: false, gurbani: false };
    if (top.noconv) return text;
    const decoded = decodeEntities(text);
    const converted = api.convScript(decoded, lang, top.gurbani);
    return api.escapeHtml(converted);
  });
}

const queue = [];
const results = [];
function runTest(name, fn) {
  queue.push({ name, fn });
}

// Test 1: HTML injection attempts in BaniDB format across both Padchhed & Larivaar modes and all 4 languages
runTest("HTML injection neutralized in BaniDB format (Padchhed & Larivaar, across pa, en, hi, ur)", () => {
  const maliciousBaniDb = {
    date: { gregorian: { year: 2026, month: 12, date: 22 } },
    shabads: [{
      shabadInfo: {
        pageNo: "608<img src=x onerror=alert(1)>",
        raag: {
          unicode: "ਰਾਗੁ ਸੋਰਠਿ <img src=x onerror=alert(1)> & \"Test\" 'Quote'",
          english: "Raag Sorath <details open ontoggle=alert(1)> & \"Test\" 'Quote'"
        }
      },
      verses: [{
        verse: { unicode: "ਸੋਰਠਿ ਮਹਲਾ ੫ ॥ <img src=padchhed onerror=alert(2)>" },
        larivaar: { unicode: "ਸੋਰਠਿਮਹਲਾ੫॥<iframe src=javascript:alert(3)>" },
        translation: {
          pu: { ss: { unicode: "ਪੰਜਾਬੀ ਅਰਥ <script>alert(4)</script> & \"quote\"" } },
          en: { bdb: "English meaning <img src=x onload=alert(5)> & 'quote'" }
        }
      }]
    }]
  };

  for (const larivaar of [false, true]) {
    for (const lang of ["pa", "en", "hi", "ur"]) {
      const { sandbox, api, getEl } = createHarness({
        lang,
        initialStorage: { punjabi_calendar_gb_prefs_v1: JSON.stringify({ larivaar, arthPa: true, arthEn: true }) }
      });
      sandbox.window.__onNativeHukamnama(JSON.stringify(maliciousBaniDb));
      const rawHtml = getEl("ui-hukam-content").innerHTML;
      const outHtml = simulateDomScriptConversion(rawHtml, api, lang);
      assertNoInjectedMarkup(outHtml, `BaniDB-${lang}-larivaar:${larivaar}`);
      assert.strictEqual(api.getHukamState().data.ang, 1, "Tainted string pageNo must normalize to fallback Ang 1");
      if (larivaar) {
        assert.ok(outHtml.includes("&lt;iframe"), `[${lang}] Larivaar mode must escape <iframe> payload`);
        assert.ok(outHtml.includes('class="gb-tuk larivaar"'), `[${lang}] Larivaar CSS class must be applied`);
      } else {
        assert.ok(outHtml.includes("&lt;img src=padchhed"), `[${lang}] Padchhed mode must escape <img> payload`);
      }
      assert.ok(outHtml.includes("&amp; &quot;Test&quot; &#39;Quote&#39;"), `[${lang}] Expected escaped &, ", ' in pill`);
    }
  }
});

// Test 2: HTML injection attempts in GurbaniNow fallback format across BOTH Padchhed & Larivaar modes
runTest("HTML injection neutralized in GurbaniNow fallback format (Padchhed & Larivaar)", () => {
  const maliciousGurbaniNow = {
    date: { gregorian: { year: 2026, monthno: 12, date: 22 } },
    hukamnamainfo: {
      pageno: "<img src=x onerror=alert(9)>",
      raag: {
        unicode: "<marquee onstart=alert(1)>ਧਨਾਸਰੀ</marquee>",
        english: "<iframe src=javascript:alert(1)>Dhanaasaree</iframe>"
      }
    },
    hukamnama: [{
      line: {
        gurmukhi: { unicode: "ਧਨਾਸਰੀ ਮਹਲਾ ੫ ॥ <img src=gnpad onerror=alert(2)>" },
        larivaar: { unicode: "ਧਨਾਸਰੀਮਹਲਾ੫॥<img/onerror=alert(3)/src=gnlari>" },
        translation: {
          punjabi: { default: { unicode: "ਅਰਥ <details ontoggle=alert(4)>" } },
          english: { default: "Meaning <object data=javascript:alert(5)>" }
        }
      }
    }]
  };

  for (const larivaar of [false, true]) {
    for (const lang of ["pa", "en", "hi", "ur"]) {
      const { sandbox, api, getEl } = createHarness({
        lang,
        initialStorage: { punjabi_calendar_gb_prefs_v1: JSON.stringify({ larivaar, arthPa: true, arthEn: true }) }
      });
      sandbox.window.__onNativeHukamnama(JSON.stringify(maliciousGurbaniNow));
      const outHtml = simulateDomScriptConversion(getEl("ui-hukam-content").innerHTML, api, lang);
      assertNoInjectedMarkup(outHtml, `GurbaniNow-${lang}-larivaar:${larivaar}`);
      assert.strictEqual(api.getHukamState().data.ang, 1, "Non-integer pageno must normalize to 1");
      assert.ok(outHtml.includes("&lt;marquee") || outHtml.includes("&lt;iframe"), "Raag HTML tags must be entity-escaped");
      if (larivaar) {
        assert.ok(outHtml.includes("src=gnlari&gt;"), `[${lang}] GurbaniNow Larivaar payload must be rendered & escaped`);
      } else {
        assert.ok(outHtml.includes("&lt;img src=gnpad"), `[${lang}] GurbaniNow Padchhed payload must be rendered & escaped`);
      }
    }
  }
});

// Test 3: Cached malicious responses (both localStorage web cache & Android SharedPreferences native cache)
runTest("Cached malicious responses in localStorage and Android native cache are safely escaped", () => {
  const poisonedRaw = JSON.stringify({
    date: { gregorian: { year: 2026, month: 12, date: 21 } },
    shabads: [{
      shabadInfo: {
        pageNo: "727\"><img src=x onerror=alert(1)>",
        raag: { unicode: "ਤਿਲੰਗ <img src=x onerror=alert(1)>", english: "Tilang <img src=x onerror=alert(1)>" }
      },
      verses: [{
        verse: { unicode: "ਤਿਲੰਗ ਮਹਲਾ ੧ ॥ <img src=x onerror=alert(2)>" },
        translation: { pu: { bdb: { unicode: "ਅਰਥ <img src=x onerror=alert(3)>" } }, en: { ssk: "Meaning <img src=x onerror=alert(4)>" } }
      }]
    }]
  });

  // 3A: Web localStorage cache path
  const webH = createHarness({
    lang: "pa",
    initialStorage: { punjabi_calendar_hukam_cache_v1: poisonedRaw }
  });
  const loadedWeb = webH.api.loadCachedHukamnama();
  assert.ok(loadedWeb, "Cached payload should parse into normalized data");
  assert.strictEqual(loadedWeb.ang, 1, "Poisoned cached pageNo must normalize to 1");
  webH.api.setHukamData(loadedWeb);
  webH.api.renderHukamnamaPage();
  assertNoInjectedMarkup(webH.getEl("ui-hukam-content").innerHTML, "Cached-localStorage");

  // 3B: Android native getCachedHukamnama() bridge path
  const nativeWrap = JSON.stringify({ source: "banidb", fetchedAt: Date.now(), raw: poisonedRaw });
  const apkH = createHarness({
    lang: "en",
    androidApp: {
      getCachedHukamnama: () => nativeWrap,
      fetchDailyHukamnama: () => {}
    }
  });
  apkH.api.requestDailyHukamnama(false);
  const apkHtml = apkH.getEl("ui-hukam-content").innerHTML;
  assertNoInjectedMarkup(apkHtml, "Cached-AndroidBridge");
  assert.ok(apkHtml.includes("Tilang &lt;img src=x onerror=alert(1)&gt;"), "Android cached Raag must be HTML-escaped");
});

// Test 4: Strict Ang / page number validation & normalization for BOTH BaniDB (pageNo) and GurbaniNow (pageno)
runTest("Invalid and boundary Ang/page numbers normalize strictly to 1..1430 in BaniDB & GurbaniNow", () => {
  const { api } = createHarness();
  const makeBaniDb = (pageNo) => ({
    date: { gregorian: { year: 2026, month: 12, date: 22 } },
    shabads: [{ shabadInfo: { pageNo }, verses: [{ verse: { unicode: "ੴ ਸਤਿਗੁਰ ਪ੍ਰਸਾਦਿ ॥" } }] }]
  });
  const makeGurbaniNow = (pageno) => ({
    date: { gregorian: { year: 2026, monthno: 12, date: 22 } },
    hukamnamainfo: { pageno },
    hukamnama: [{ line: { gurmukhi: { unicode: "ੴ ਸਤਿਗੁਰ ਪ੍ਰਸਾਦਿ ॥" } } }]
  });

  for (const [label, make] of [["BaniDB", makeBaniDb], ["GurbaniNow", makeGurbaniNow]]) {
    assert.strictEqual(api.parseHukamnamaJson(make(608)).ang, 608, `${label} valid int 608`);
    assert.strictEqual(api.parseHukamnamaJson(make("608")).ang, 608, `${label} valid numeric string "608"`);
    assert.strictEqual(api.parseHukamnamaJson(make(1)).ang, 1, `${label} min boundary 1`);
    assert.strictEqual(api.parseHukamnamaJson(make(1430)).ang, 1430, `${label} max boundary 1430`);

    for (const badAng of [0, -1, -608, 1431, 99999, 12.5, "12.5", "608px", "608<b>", "Infinity", "-5", "", null, undefined, {}, [608], true]) {
      const parsed = api.parseHukamnamaJson(make(badAng));
      assert.strictEqual(parsed.ang, 1, `[${label}] Expected bad page ${JSON.stringify(badAng)} to normalize to 1, got ${parsed.ang}`);
    }
  }
});

// Test 5: Invalid dates validation for BOTH BaniDB (month) and GurbaniNow (monthno)
runTest("Invalid dates fall back safely to today in both BaniDB (month) and GurbaniNow (monthno)", () => {
  const badBaniDates = [
    { year: 2026, month: 99, date: 10 },
    { year: 2026, month: 0, date: 10 },
    { year: 2026, month: -3, date: 10 },
    { year: 2026, month: 2, date: 31 },
    { year: "Infinity", month: 12, date: 22 },
    { year: 99999, month: 12, date: 22 },
    { year: 1500, month: 5, date: 10 },
    { year: {}, month: [], date: "bad<img onerror=1>" },
    [],
    null
  ];

  for (const g of badBaniDates) {
    const { sandbox, api, getEl } = createHarness({ lang: "pa" });
    sandbox.window.__onNativeHukamnama(JSON.stringify({
      date: { gregorian: g },
      shabads: [{ shabadInfo: { pageNo: 608 }, verses: [{ verse: { unicode: "ਸਤਿਨਾਮੁ ਵਾਹਿਗੁਰੂ ॥" } }] }]
    }));
    const hk = api.getHukamState().data;
    assert.deepStrictEqual({ y: hk.y, m: hk.m, d: hk.d }, { y: 2026, m: 11, d: 22 }, `BaniDB fallback failed for ${JSON.stringify(g)}`);
    const outHtml = getEl("ui-hukam-content").innerHTML;
    assert.ok(outHtml.includes("ਦਸੰਬਰ 2026"), "BaniDB rendered subtitle must display valid fallback date");
    assertNoInjectedMarkup(outHtml, "InvalidDate-BaniDB");
  }

  const badGurbaniNowDates = [
    { year: 2026, monthno: 0, date: 10 },
    { year: 2026, monthno: 13, date: 10 },
    { year: 2026, monthno: -1, date: 10 },
    { year: 2026, monthno: 99, date: 10 },
    { year: 2026, monthno: 2, date: 29 }, // 2026 is not a leap year
    { year: 2026, monthno: 4, date: 31 }, // April 31 does not exist
    { year: 2026, monthno: "12<script>", date: 22 },
    { year: 2105, monthno: 12, date: 22 },
    { year: 1850, monthno: 12, date: 22 },
    { year: [2026], monthno: [12], date: [22] },
    [],
    null
  ];

  for (const g of badGurbaniNowDates) {
    const { sandbox, api, getEl } = createHarness({ lang: "pa" });
    sandbox.window.__onNativeHukamnama(JSON.stringify({
      date: { gregorian: g },
      hukamnamainfo: { pageno: 608 },
      hukamnama: [{ line: { gurmukhi: { unicode: "ਸਤਿਨਾਮੁ ਵਾਹਿਗੁਰੂ ॥" } } }]
    }));
    const hk = api.getHukamState().data;
    assert.deepStrictEqual({ y: hk.y, m: hk.m, d: hk.d }, { y: 2026, m: 11, d: 22 }, `GurbaniNow fallback failed for ${JSON.stringify(g)}`);
    const outHtml = getEl("ui-hukam-content").innerHTML;
    assert.ok(outHtml.includes("ਦਸੰਬਰ 2026"), "GurbaniNow rendered subtitle must display valid fallback date");
    assertNoInjectedMarkup(outHtml, "InvalidDate-GurbaniNow");
  }

  // Valid string monthno in GurbaniNow should parse properly
  const { api: apiValidGn } = createHarness();
  const parsedGn = apiValidGn.parseHukamnamaJson({
    date: { gregorian: { year: "2026", monthno: "12", date: "16" } },
    hukamnamainfo: { pageno: "608" },
    hukamnama: [{ line: { gurmukhi: { unicode: "ੴ" } } }]
  });
  assert.deepStrictEqual({ y: parsedGn.y, m: parsedGn.m, d: parsedGn.d, ang: parsedGn.ang }, { y: 2026, m: 11, d: 16, ang: 608 });

  // Corrupted in-memory hukamState.data directly passed to renderHukamnamaPage()
  const { api, getEl } = createHarness({ lang: "en" });
  api.setHukamData({ y: 2026, m: 999, d: -5, ang: "bad", raagEn: "<b>Sorath</b>", verses: [{ g: "ੴ" }] });
  api.renderHukamnamaPage();
  const directHtml = getEl("ui-hukam-content").innerHTML;
  assertNoInjectedMarkup(directHtml, "CorruptedInMemoryState");
  assert.ok(directHtml.includes("&lt;b&gt;Sorath&lt;/b&gt; · Ang 1"));
});

// Test 6: Non-string API fields, array-vs-object shabads lookup hardening, and malformed structures
runTest("BaniDB shabads rejects array entries and handles malformed structures without crashing", () => {
  const { api, getEl, sandbox } = createHarness({ lang: "pa" });

  // Top-level and nested array-disguised-as-object malformed inputs
  const fakeArrayShabad = [];
  fakeArrayShabad.verses = [{ verse: { unicode: "Fake array shabad must be rejected" } }];
  fakeArrayShabad.shabadInfo = { pageNo: 777 };

  for (const topBad of [
    null, undefined, "", "not json", "[]", [], 42, true,
    { shabads: [null, 123, {}, [], ["nested"]] },
    { shabads: [fakeArrayShabad] },
    { hukamnama: [null, {}, [], [["nested"]]] }
  ]) {
    assert.strictEqual(api.parseHukamnamaJson(topBad), null, "Array or non-object shabad/row entries must be rejected");
  }

  // Leading array entries & empty objects before a legitimate shabad object must NOT shadow real shabadInfo!
  const mixedShabadsBaniDb = {
    date: { gregorian: ["array-not-object"] },
    shabads: [
      null,
      [],
      [{ shabadInfo: { pageNo: 999 }, verses: [{ verse: { unicode: "Nested array element" } }] }],
      fakeArrayShabad,
      { shabadInfo: { pageNo: 999 }, verses: [] }, // empty shabad with 0 valid verses
      {
        shabadInfo: {
          pageNo: 608,
          raag: { unicode: "ਰਾਗੁ ਸੋਰਠਿ", english: "Raag Sorath" }
        },
        verses: [
          null,
          42,
          ["array-verse-must-be-ignored"],
          { verse: ["array-not-plain-object"] },
          { verse: { unicode: { notString: true } } },
          {
            verse: { unicode: "ਕਿਸ ਹਉ ਜਾਚੀ ਕਿਸ ਆਰਾਧੀ ਜਾ ਸਭੁ ਕੋ ਕੀਤਾ ਹੋਸੀ ॥੧॥ ਰਹਾਉ ॥" },
            larivaar: ["array-larivaar"],
            translation: {
              pu: { ss: ["array-ss"], bdb: { unicode: 12345 } },
              en: ["array-en"]
            }
          }
        ]
      }
    ]
  };

  sandbox.window.__onNativeHukamnama(JSON.stringify(mixedShabadsBaniDb));
  const hk = api.getHukamState().data;
  assert.ok(hk, "Legitimate non-array shabad after malformed array entries must parse");
  assert.strictEqual(hk.ang, 608, "shabadInfo from real shabad with valid verses must be preserved (not shadowed by leading [] or empty shabad)");
  assert.strictEqual(hk.raagPa, "ਰਾਗੁ ਸੋਰਠਿ");
  assert.strictEqual(hk.raagEn, "Raag Sorath");
  assert.strictEqual(hk.verses.length, 1);
  assert.strictEqual(hk.verses[0].p, "");
  assert.strictEqual(hk.verses[0].e, "");

  const outHtml = getEl("ui-hukam-content").innerHTML;
  assert.ok(outHtml.includes("ਕਿਸ ਹਉ ਜਾਚੀ"));
  assertNoInjectedMarkup(outHtml, "ArrayHardening");

  // Trigger copy & share handlers to ensure no crash
  getEl("hk-copy-btn").listeners.click();
  assert.ok(sandbox.__lastCopied.includes("ਕਿਸ ਹਉ ਜਾਚੀ"), "Copy handler must succeed");
  getEl("hk-share-btn").listeners.click();
  assert.ok(Array.isArray(sandbox.__lastShareArgs), "Share handler must succeed");
});

// Test 7: Browser/PWA fetch success, BaniDB -> GurbaniNow fallback, and dual-failure handling
runTest("Browser/PWA fetch primary success, GurbaniNow fallback, and dual-failure paths work safely", async () => {
  const validBaniJson = JSON.stringify({
    date: { gregorian: { year: 2026, month: 12, date: 22 } },
    shabads: [{
      shabadInfo: { pageNo: 608, raag: { unicode: "ਰਾਗੁ ਸੋਰਠਿ", english: "Raag Sorath <img src=x onerror=1>" } },
      verses: [{ verse: { unicode: "ਸੋਰਠਿ ਮਹਲਾ ੫ ॥" } }]
    }]
  });
  const validGnJson = JSON.stringify({
    date: { gregorian: { year: 2026, monthno: 12, date: 22 } },
    hukamnamainfo: { pageno: 617, raag: { unicode: "ਰਾਗੁ ਸੋਰਠਿ", english: "Raag Sorath (Fallback) <b>tag</b>" } },
    hukamnama: [{ line: { gurmukhi: { unicode: "ਸੋਰਠਿ ਮਹਲਾ ੫ ਘਰੁ ੨ ॥" } } }]
  });

  // 7A: Primary BaniDB succeeds -> GurbaniNow never called
  const callsA = [];
  const hA = createHarness({
    lang: "en",
    fetch: async (url) => {
      callsA.push(url);
      return { ok: true, headers: { get: () => String(Buffer.byteLength(validBaniJson)) }, text: async () => validBaniJson };
    }
  });
  await hA.api.requestDailyHukamnama(true);
  assert.strictEqual(callsA.length, 1, "Only BaniDB should be called when primary succeeds");
  assert.ok(callsA[0].startsWith("https://api.banidb.com/v2/hukamnamas/today?t="));
  assert.strictEqual(hA.api.getHukamState().data.ang, 608);
  assert.strictEqual(hA.api.getHukamState().loading, false);
  assert.strictEqual(hA.api.getHukamState().error, false);
  assertNoInjectedMarkup(hA.getEl("ui-hukam-content").innerHTML, "FetchPrimary");
  assert.ok(hA.getEl("ui-hukam-content").innerHTML.includes("&lt;img src=x onerror=1&gt;"));

  // 7B: Primary BaniDB fails (network error or malformed JSON) -> GurbaniNow fallback succeeds
  const callsB = [];
  const hB = createHarness({
    lang: "en",
    fetch: async (url) => {
      callsB.push(url);
      if (url.includes("banidb.com")) return { ok: true, text: async () => "{\"malformed\":[]" };
      return { ok: true, text: async () => validGnJson };
    }
  });
  await hB.api.requestDailyHukamnama(true);
  assert.strictEqual(callsB.length, 2, "Must fall back to GurbaniNow when BaniDB payload is invalid");
  assert.ok(callsB[1].startsWith("https://api.gurbaninow.com/v2/hukamnama/today?t="));
  assert.strictEqual(hB.api.getHukamState().data.ang, 617);
  assertNoInjectedMarkup(hB.getEl("ui-hukam-content").innerHTML, "FetchFallback");
  assert.ok(hB.getEl("ui-hukam-content").innerHTML.includes("&lt;b&gt;tag&lt;/b&gt;"));

  // 7C: Both endpoints fail -> graceful error state (no crash), and cached copy preserved if present
  const hC = createHarness({
    lang: "pa",
    fetch: async () => { throw new Error("Network down"); }
  });
  await hC.api.requestDailyHukamnama(true);
  assert.strictEqual(hC.api.getHukamState().loading, false);
  assert.strictEqual(hC.api.getHukamState().error, true);
  assert.strictEqual(hC.api.getHukamState().data, null);
  assert.ok(hC.getEl("ui-hukam-content").innerHTML.includes("hk-retry-btn"), "Retry button UI must render cleanly");

  const hCachedOffline = createHarness({
    lang: "en",
    initialStorage: { punjabi_calendar_hukam_cache_v1: validBaniJson },
    fetch: async () => ({ ok: false })
  });
  await hCachedOffline.api.requestDailyHukamnama(true);
  assert.strictEqual(hCachedOffline.api.getHukamState().data.ang, 608, "Cached Hukamnama preserved when offline");
  assert.strictEqual(hCachedOffline.api.getHukamState().fromCache, true);
  assert.ok(hCachedOffline.getEl("ui-toast").textContent.includes("Offline"), "Offline toast displayed in #ui-toast");
});

// Test 8: Browser/PWA oversized response handling (Content-Length header, streaming chunks, text() fallback, and direct parser call)
runTest("Oversized responses in browser/PWA fetch and parser are safely rejected without crashing", async () => {
  const validFallbackJson = JSON.stringify({
    date: { gregorian: { year: 2026, monthno: 12, date: 22 } },
    hukamnamainfo: { pageno: 500, raag: { unicode: "ਗੂਜਰੀ", english: "Goojaree" } },
    hukamnama: [{ line: { gurmukhi: { unicode: "ਗੂਜਰੀ ਮਹਲਾ ੫ ॥" } } }]
  });

  // 8A: Oversized Content-Length header on primary API cancels body immediately and falls back to secondary API
  let bodyCancelCalled = false;
  let textReadCalled = false;
  const hCL = createHarness({
    lang: "en",
    fetch: async (url) => {
      if (url.includes("banidb.com")) {
        return {
          ok: true,
          headers: { get: (k) => (k.toLowerCase() === "content-length" ? String(2 * 1024 * 1024) : null) },
          body: { cancel: async () => { bodyCancelCalled = true; } },
          text: async () => { textReadCalled = true; return "should-not-be-read"; }
        };
      }
      return { ok: true, text: async () => validFallbackJson };
    }
  });
  await hCL.api.requestDailyHukamnama(true);
  assert.strictEqual(bodyCancelCalled, true, "Oversized Content-Length must cancel response body");
  assert.strictEqual(textReadCalled, false, "Oversized Content-Length must not buffer res.text()");
  assert.strictEqual(hCL.api.getHukamState().data.ang, 500, "Must fall back cleanly to secondary API");

  // 8B: Streaming ReadableStream without Content-Length exceeding HUKAM_MAX_RAW_BYTES cancels stream mid-flight
  let streamCancelled = false;
  let chunksRead = 0;
  const enc = new TextEncoder();
  const bigChunk = enc.encode("A".repeat(128 * 1024)); // 128 KB per chunk
  const hStream = createHarness({
    lang: "en",
    fetch: async (url) => {
      if (url.includes("banidb.com")) {
        return {
          ok: true,
          headers: { get: () => null },
          body: {
            getReader() {
              return {
                async read() {
                  chunksRead++;
                  if (chunksRead > 20) return { done: true };
                  return { done: false, value: bigChunk };
                },
                async cancel() { streamCancelled = true; }
              };
            }
          }
        };
      }
      return { ok: false };
    }
  });
  await hStream.api.requestDailyHukamnama(true);
  assert.strictEqual(streamCancelled, true, "Streaming reader must be cancelled once HUKAM_MAX_RAW_BYTES is exceeded");
  assert.ok(chunksRead <= 6, `Stream should abort right after exceeding 512 KB (read ${chunksRead} chunks of 128 KB)`);
  assert.strictEqual(hStream.api.getHukamState().error, true);
  assert.strictEqual(hStream.api.getHukamState().data, null);

  // 8C: Non-streaming res.text() oversized payload & direct parseHukamnamaJson / localStorage cache oversized string
  const hugeJson = `{"date":{"gregorian":{"year":2026,"month":12,"date":22}},"shabads":[{"shabadInfo":{"pageNo":1},"verses":[{"verse":{"unicode":"${"ੴ".repeat(340 * 1024)}"}}]}]}`;
  assert.ok(hugeJson.length > hStream.api.HUKAM_MAX_RAW_CHARS);
  assert.strictEqual(hStream.api.parseHukamnamaJson(hugeJson), null, "parseHukamnamaJson must reject strings > HUKAM_MAX_RAW_CHARS");

  const hHugeFetch = createHarness({
    lang: "pa",
    initialStorage: { punjabi_calendar_hukam_cache_v1: hugeJson },
    fetch: async () => ({ ok: true, text: async () => hugeJson })
  });
  assert.strictEqual(hHugeFetch.api.loadCachedHukamnama(), null, "Oversized cached string must be ignored safely");
  await hHugeFetch.api.requestDailyHukamnama(true);
  assert.strictEqual(hHugeFetch.api.getHukamState().data, null);
  assert.strictEqual(hHugeFetch.api.getHukamState().error, true);
});

// Test 9: Maximum verses count handling (caps excessive verse arrays safely without crashing or truncating normal Hukamnamas)
runTest("Maximum verses count caps excessive payloads safely while preserving normal Hukamnamas", () => {
  const { api, getEl } = createHarness({ lang: "pa" });
  const maxV = api.HUKAM_MAX_VERSES;
  assert.ok(Number.isInteger(maxV) && maxV >= 100 && maxV <= 500, `Expected reasonable HUKAM_MAX_VERSES, got ${maxV}`);

  // 9A: BaniDB payload with maxV + 150 verses is safely capped to maxV
  const manyBaniVerses = Array.from({ length: maxV + 150 }, (_, i) => ({
    verse: { unicode: `ਸਤਿਨਾਮੁ ਪੰਗਤੀ ${i + 1} ॥` },
    translation: { pu: { ss: { unicode: `ਅਰਥ ${i + 1}` } }, en: { bdb: `Meaning ${i + 1}` } }
  }));
  const parsedBani = api.parseHukamnamaJson({
    date: { gregorian: { year: 2026, month: 12, date: 22 } },
    shabads: [{ shabadInfo: { pageNo: 608 }, verses: manyBaniVerses }]
  });
  assert.ok(parsedBani, "Payload with > HUKAM_MAX_VERSES must still parse cleanly without crashing");
  assert.strictEqual(parsedBani.verses.length, maxV, `BaniDB verses must cap at ${maxV}`);
  assert.strictEqual(parsedBani.verses[0].g, "ਸਤਿਨਾਮੁ ਪੰਗਤੀ 1 ॥");
  assert.strictEqual(parsedBani.verses[maxV - 1].g, `ਸਤਿਨਾਮੁ ਪੰਗਤੀ ${maxV} ॥`);

  // 9B: GurbaniNow payload with maxV + 120 lines is safely capped to maxV
  const manyGnRows = Array.from({ length: maxV + 120 }, (_, i) => ({
    line: { gurmukhi: { unicode: `ਗੁਰਬਾਣੀ ਪੰਗਤੀ ${i + 1} ॥` } }
  }));
  const parsedGn = api.parseHukamnamaJson({
    date: { gregorian: { year: 2026, monthno: 12, date: 22 } },
    hukamnamainfo: { pageno: 608 },
    hukamnama: manyGnRows
  });
  assert.ok(parsedGn);
  assert.strictEqual(parsedGn.verses.length, maxV, `GurbaniNow verses must cap at ${maxV}`);

  // 9C: Defense-in-depth cap in renderGurbaniVersesHtml / renderHukamnamaPage if in-memory state has > maxV items
  const inMemoryMany = Array.from({ length: maxV + 100 }, (_, i) => ({ g: `ਪੰਗਤੀ ${i + 1} ॥`, p: "", e: "" }));
  api.setHukamData({ y: 2026, m: 11, d: 22, ang: 608, raagPa: "ਸੋਰਠਿ", raagEn: "Sorath", verses: inMemoryMany });
  api.renderHukamnamaPage();
  const renderedHtml = getEl("ui-hukam-content").innerHTML;
  const renderedVerseCount = (renderedHtml.match(/class="gb-verse\b/g) || []).length;
  assert.strictEqual(renderedVerseCount, maxV, `DOM renderer must cap rendered .gb-verse blocks at ${maxV}`);
  assertNoInjectedMarkup(renderedHtml, "MaxVersesRender");
});

// Test 10: Preserve valid Gurbani text, Punjabi/English translations, and 4-language (pa, en, hi, ur) script conversion
runTest("Valid Gurbani Hukamnama text and 4-language (pa, en, hi, ur) rendering & conversion preserved", () => {
  const validPayload = {
    date: { gregorian: { year: 2026, month: 12, date: 16 } },
    shabads: [{
      shabadInfo: {
        pageNo: 608,
        raag: { unicode: "ਰਾਗੁ ਸੋਰਠਿ", english: "Raag Sorath" }
      },
      verses: [{
        verse: { unicode: "ਸੋਰਠਿ ਮਹਲਾ ੫ ਘਰੁ ੧ ਤਿਤੁਕੇ ॥" },
        larivaar: { unicode: "ਸੋਰਠਿਮਹਲਾ੫ਘਰੁ੧ਤਿਤੁਕੇ॥" },
        translation: {
          pu: { ss: { unicode: "ਹੇ ਭਾਈ! ਹਰੇਕ ਜੀਵ ਪਰਮਾਤਮਾ ਦਾ ਪੈਦਾ ਕੀਤਾ ਹੋਇਆ ਹੈ।" } },
          en: { bdb: "Sorat'h, Fifth Mehla, First House, Thi-Thukay:" }
        }
      }]
    }]
  };

  // Punjabi (Gurmukhi)
  const hPa = createHarness({ lang: "pa" });
  hPa.sandbox.window.__onNativeHukamnama(JSON.stringify(validPayload));
  const htmlPa = hPa.getEl("ui-hukam-content").innerHTML;
  assert.ok(htmlPa.includes("ਰਾਗੁ ਸੋਰਠਿ · ਅੰਗ 608"), "Punjabi pill preserved");
  assert.ok(htmlPa.includes("ਸੋਰਠਿ ਮਹਲਾ ੫ ਘਰੁ ੧ ਤਿਤੁਕੇ\u00A0॥"), "Gurbani tuk & non-breaking danda preserved");
  assert.ok(htmlPa.includes("ਹੇ ਭਾਈ! ਹਰੇਕ ਜੀਵ ਪਰਮਾਤਮਾ ਦਾ ਪੈਦਾ ਕੀਤਾ ਹੋਇਆ ਹੈ।"), "Punjabi Viakhia preserved");

  // English
  const hEn = createHarness({ lang: "en" });
  hEn.sandbox.window.__onNativeHukamnama(JSON.stringify(validPayload));
  const htmlEn = hEn.getEl("ui-hukam-content").innerHTML;
  assert.ok(htmlEn.includes("Raag Sorath · Ang 608"), "English pill preserved");
  assert.ok(htmlEn.includes("Sorat&#39;h, Fifth Mehla, First House, Thi-Thukay:"), "English translation preserved & apostrophe escaped");

  // Hindi (Devanagari script conversion)
  const hHi = createHarness({ lang: "hi" });
  hHi.sandbox.window.__onNativeHukamnama(JSON.stringify(validPayload));
  const htmlHi = simulateDomScriptConversion(hHi.getEl("ui-hukam-content").innerHTML, hHi.api, "hi");
  assertNoInjectedMarkup(htmlHi, "Valid-hi");
  assert.ok(/[\u0900-\u097F]/.test(htmlHi), "Hindi rendering must transliterate Gurmukhi into Devanagari");
  assert.ok(htmlHi.includes("सोरठि महला ५"), "Gurbani tuk transliterated accurately into Devanagari (pure mode)");
  assert.ok(htmlHi.includes("Sorat&#39;h, Fifth Mehla, First House, Thi-Thukay:"), "English [data-noconv] translation untouched in Hindi mode");
  hHi.getEl("hk-copy-btn").listeners.click();
  assert.ok(hHi.sandbox.__lastCopied.includes("सोरठि महला ५"), "Hindi copy output converts Gurbani tuk to Devanagari");

  // Shahmukhi / Urdu (Perso-Arabic script conversion)
  const hUr = createHarness({ lang: "ur" });
  hUr.sandbox.window.__onNativeHukamnama(JSON.stringify(validPayload));
  const htmlUr = simulateDomScriptConversion(hUr.getEl("ui-hukam-content").innerHTML, hUr.api, "ur");
  assertNoInjectedMarkup(htmlUr, "Valid-ur");
  assert.ok(/[\u0600-\u06FF]/.test(htmlUr), "Shahmukhi/Urdu rendering must transliterate Gurmukhi into Perso-Arabic script");
  assert.ok(htmlUr.includes("Sorat&#39;h, Fifth Mehla, First House, Thi-Thukay:"), "English [data-noconv] translation untouched in Urdu mode");
  hUr.getEl("hk-copy-btn").listeners.click();
  assert.ok(/[\u0600-\u06FF]/.test(hUr.sandbox.__lastCopied), "Shahmukhi/Urdu copy output converts Gurmukhi to Perso-Arabic script");
});

(async () => {
  for (const { name, fn } of queue) {
    try {
      await fn();
      results.push({ name, status: "PASS" });
      console.log(`PASS: ${name}`);
    } catch (err) {
      results.push({ name, status: "FAIL", error: err.message });
      console.error(`FAIL: ${name}\n  ${err.stack || err.message}`);
      process.exitCode = 1;
    }
  }
  console.log(`\nSecurity Regression Summary: ${results.filter(r => r.status === "PASS").length}/${results.length} PASSED`);
})();
