#!/usr/bin/env node
// Security regression tests for Hukamnama API parsing, caching, and DOM rendering (Task 1: DOM XSS fix).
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

  let nativeCachedPayload = opts.nativeCachedPayload || "";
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
    copyText: (txt) => { sandbox.__lastCopied = txt; },
    showToast: (msg) => { sandbox.__lastToast = msg; }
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
    `this.__api = { escapeHtml, convScript, parseHukamnamaJson, loadCachedHukamnama, requestDailyHukamnama, renderHukamnamaPage, renderGurbaniVersesHtml, pickHukamMainQuote, getHukamState: () => hukamState, setHukamData: (d) => { hukamState.data = d; } };`,
    sandbox
  );
  return { sandbox, api: sandbox.__api, getEl, storage, setNativeCache: (v) => { nativeCachedPayload = v; }, getNativeCache: () => nativeCachedPayload };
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

const results = [];
function runTest(name, fn) {
  try {
    fn();
    results.push({ name, status: "PASS" });
    console.log(`PASS: ${name}`);
  } catch (err) {
    results.push({ name, status: "FAIL", error: err.message });
    console.error(`FAIL: ${name}\n  ${err.stack || err.message}`);
    process.exitCode = 1;
  }
}

// Test 1: HTML injection attempts in BaniDB response format (raagPa, raagEn, pageNo, and all verse fields) across all 4 languages
runTest("HTML injection neutralized in BaniDB format across pa, en, hi, ur", () => {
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
        verse: { unicode: "ਸੋਰਠਿ ਮਹਲਾ ੫ ॥ <img src=x onerror=alert(2)>" },
        larivaar: { unicode: "ਸੋਰਠਿਮਹਲਾ੫॥<iframe src=javascript:alert(3)>" },
        translation: {
          pu: { ss: { unicode: "ਪੰਜਾਬੀ ਅਰਥ <script>alert(4)</script> & \"quote\"" } },
          en: { bdb: "English meaning <img src=x onload=alert(5)> & 'quote'" }
        }
      }]
    }]
  };

  for (const lang of ["pa", "en", "hi", "ur"]) {
    const { sandbox, api, getEl } = createHarness({ lang });
    sandbox.window.__onNativeHukamnama(JSON.stringify(maliciousBaniDb));
    const outHtml = getEl("ui-hukam-content").innerHTML;
    assertNoInjectedMarkup(outHtml, `BaniDB-${lang}`);
    assert.strictEqual(api.getHukamState().data.ang, 1, "Tainted string pageNo must normalize to fallback Ang 1");
    assert.ok(outHtml.includes("&lt;img"), `[${lang}] Expected &lt;img entity in escaped HTML`);
    assert.ok(outHtml.includes("&amp; &quot;Test&quot; &#39;Quote&#39;"), `[${lang}] Expected escaped &, ", ' in pill`);
  }
});

// Test 2: HTML injection attempts in GurbaniNow fallback response format (raagPa, raagEn, pageno, verses, larivaar mode)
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
        gurmukhi: { unicode: "ਧਨਾਸਰੀ ਮਹਲਾ ੫ ॥ <img src=1 onerror=alert(2)>" },
        larivaar: { unicode: "ਧਨਾਸਰੀਮਹਲਾ੫॥<img/onerror=alert(3)/src=x>" },
        translation: {
          punjabi: { default: { unicode: "ਅਰਥ <details ontoggle=alert(4)>" } },
          english: { default: "Meaning <object data=javascript:alert(5)>" }
        }
      }
    }]
  };

  for (const lang of ["pa", "en"]) {
    const { sandbox, api, getEl } = createHarness({ lang, initialStorage: { punjabi_calendar_gb_prefs_v1: JSON.stringify({ larivaar: true, arthPa: true, arthEn: true }) } });
    sandbox.window.__onNativeHukamnama(JSON.stringify(maliciousGurbaniNow));
    const outHtml = getEl("ui-hukam-content").innerHTML;
    assertNoInjectedMarkup(outHtml, `GurbaniNow-${lang}`);
    assert.strictEqual(api.getHukamState().data.ang, 1, "Non-integer pageno must normalize to 1");
    assert.ok(outHtml.includes("&lt;marquee") || outHtml.includes("&lt;iframe"), "Raag HTML tags must be entity-escaped");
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

// Test 4: Strict Ang / page number validation & normalization
runTest("Invalid and boundary Ang/page numbers normalize strictly to 1..1430 integers", () => {
  const { api } = createHarness();
  const makePayload = (pageNo) => ({
    date: { gregorian: { year: 2026, month: 12, date: 22 } },
    shabads: [{ shabadInfo: { pageNo }, verses: [{ verse: { unicode: "ੴ ਸਤਿਗੁਰ ਪ੍ਰਸਾਦਿ ॥" } }] }]
  });

  assert.strictEqual(api.parseHukamnamaJson(makePayload(608)).ang, 608);
  assert.strictEqual(api.parseHukamnamaJson(makePayload("608")).ang, 608);
  assert.strictEqual(api.parseHukamnamaJson(makePayload(1)).ang, 1);
  assert.strictEqual(api.parseHukamnamaJson(makePayload(1430)).ang, 1430);

  for (const badAng of [0, -1, -608, 1431, 99999, 12.5, "12.5", "608px", "608<b>", "Infinity", "-5", "", null, undefined, {}, [608], true]) {
    const parsed = api.parseHukamnamaJson(makePayload(badAng));
    assert.strictEqual(parsed.ang, 1, `Expected bad pageNo ${JSON.stringify(badAng)} to normalize to 1, got ${parsed.ang}`);
  }
});

// Test 5: Invalid dates validation (prevents GREG_MONTHS[hk.m] undefined TypeError crash)
runTest("Invalid dates fall back safely to today without crashing renderHukamnamaPage", () => {
  const badDates = [
    { year: 2026, month: 99, date: 10 },
    { year: 2026, month: 0, date: 10 },
    { year: 2026, month: -3, date: 10 },
    { year: 2026, month: 2, date: 31 }, // non-existent Feb 31
    { year: "Infinity", month: 12, date: 22 },
    { year: 99999, month: 12, date: 22 },
    { year: 1500, month: 5, date: 10 },
    { year: {}, month: [], date: "bad<img onerror=1>" },
    null
  ];

  for (const g of badDates) {
    const { sandbox, api, getEl } = createHarness({ lang: "pa" });
    sandbox.window.__onNativeHukamnama(JSON.stringify({
      date: { gregorian: g },
      shabads: [{ shabadInfo: { pageNo: 608 }, verses: [{ verse: { unicode: "ਸਤਿਨਾਮੁ ਵਾਹਿਗੁਰੂ ॥" } }] }]
    }));
    const hk = api.getHukamState().data;
    assert.deepStrictEqual({ y: hk.y, m: hk.m, d: hk.d }, { y: 2026, m: 11, d: 22 }, `Expected fallback to today for ${JSON.stringify(g)}`);
    const outHtml = getEl("ui-hukam-content").innerHTML;
    assert.ok(outHtml.includes("ਦਸੰਬਰ 2026"), "Rendered subtitle must display valid fallback date without crashing");
    assertNoInjectedMarkup(outHtml, "InvalidDate");
  }

  // Also test corrupted in-memory hukamState.data directly passed to renderHukamnamaPage()
  const { api, getEl } = createHarness({ lang: "en" });
  api.setHukamData({ y: 2026, m: 999, d: -5, ang: "bad", raagEn: "<b>Sorath</b>", verses: [{ g: "ੴ" }] });
  api.renderHukamnamaPage();
  const directHtml = getEl("ui-hukam-content").innerHTML;
  assertNoInjectedMarkup(directHtml, "CorruptedInMemoryState");
  assert.ok(directHtml.includes("&lt;b&gt;Sorath&lt;/b&gt; · Ang 1"));
});

// Test 6: Non-string API fields & malformed structures do not crash parser, renderer, copy, or share
runTest("Non-string API fields and malformed structures are safely handled without crashing", () => {
  const { api, getEl, sandbox } = createHarness({ lang: "pa" });

  // Top-level malformed inputs
  for (const topBad of [null, undefined, "", "not json", "[]", [], 42, true, { shabads: [null, 123, {}] }, { hukamnama: [null, {}] }]) {
    assert.strictEqual(api.parseHukamnamaJson(topBad), null);
  }

  // Object with non-string metadata and mixed invalid/valid verses
  const nonStringBaniDb = {
    date: { gregorian: "not-an-object" },
    shabads: [
      null,
      {
        shabadInfo: {
          pageNo: { bad: true },
          raag: { unicode: { obj: 1 }, english: [1, 2, 3] }
        },
        verses: [
          null,
          42,
          { verse: { unicode: { notString: true } } },
          {
            verse: { unicode: "ਕਿਸ ਹਉ ਜਾਚੀ ਕਿਸ ਆਰਾਧੀ ਜਾ ਸਭੁ ਕੋ ਕੀਤਾ ਹੋਸੀ ॥੧॥ ਰਹਾਉ ॥" },
            larivaar: { unicode: 99999 },
            translation: {
              pu: { ss: { unicode: ["array-not-string"] }, bdb: { unicode: 12345 } },
              en: { bdb: { bad: "obj" }, ssk: false }
            }
          }
        ]
      }
    ]
  };

  sandbox.window.__onNativeHukamnama(JSON.stringify(nonStringBaniDb));
  const hk = api.getHukamState().data;
  assert.ok(hk, "Valid verse inside partially malformed payload should still parse");
  assert.strictEqual(hk.ang, 1);
  assert.strictEqual(hk.raagPa, "ਗੁਰਬਾਣੀ");
  assert.strictEqual(hk.raagEn, "Gurbani");
  assert.strictEqual(hk.verses.length, 1);
  assert.strictEqual(hk.verses[0].p, "");
  assert.strictEqual(hk.verses[0].e, "");

  const outHtml = getEl("ui-hukam-content").innerHTML;
  assert.ok(outHtml.includes("ਕਿਸ ਹਉ ਜਾਚੀ"));
  assertNoInjectedMarkup(outHtml, "NonStringFields");

  // Trigger copy & share handlers to ensure no crash
  getEl("hk-copy-btn").listeners.click();
  assert.ok(sandbox.__lastCopied.includes("ਕਿਸ ਹਉ ਜਾਚੀ"), "Copy handler must succeed");
  getEl("hk-share-btn").listeners.click();
  assert.ok(Array.isArray(sandbox.__lastShareArgs), "Share handler must succeed");
});

// Test 7: Preserve valid Gurbani text, Punjabi/English translations, and 4-language rendering
runTest("Valid Gurbani Hukamnama text and language switching preserved intact", () => {
  const validPayload = {
    date: { gregorian: { year: 2026, month: 12, date: 16 } },
    shabads: [{
      shabadInfo: {
        pageNo: 608,
        raag: { unicode: "ਰਾਗੁ ਸੋਰਠਿ", english: "Raag Sorath" }
      },
      verses: [{
        verse: { unicode: "ਸੋਰਠਿ ਮਹਲਾ ੫ ਘਰੁ ੧ ਤਿਤੁਕੇ" },
        larivaar: { unicode: "ਸੋਰਠਿਮਹਲਾ੫ਘਰੁ੧ਤਿਤੁਕੇ" },
        translation: {
          pu: { ss: { unicode: "ਹੇ ਭਾਈ! ਹਰੇਕ ਜੀਵ ਪਰਮਾਤਮਾ ਦਾ ਪੈਦਾ ਕੀਤਾ ਹੋਇਆ ਹੈ।" } },
          en: { bdb: "Sorat'h, Fifth Mehla, First House, Thi-Thukay:" }
        }
      }]
    }]
  };

  const hPa = createHarness({ lang: "pa" });
  hPa.sandbox.window.__onNativeHukamnama(JSON.stringify(validPayload));
  const htmlPa = hPa.getEl("ui-hukam-content").innerHTML;
  assert.ok(htmlPa.includes("ਰਾਗੁ ਸੋਰਠਿ · ਅੰਗ 608"), "Punjabi pill preserved");
  assert.ok(htmlPa.includes("ਸੋਰਠਿ ਮਹਲਾ ੫ ਘਰੁ ੧ ਤਿਤੁਕੇ"), "Gurbani tuk preserved");
  assert.ok(htmlPa.includes("ਹੇ ਭਾਈ! ਹਰੇਕ ਜੀਵ ਪਰਮਾਤਮਾ ਦਾ ਪੈਦਾ ਕੀਤਾ ਹੋਇਆ ਹੈ।"), "Punjabi Viakhia preserved");

  const hEn = createHarness({ lang: "en" });
  hEn.sandbox.window.__onNativeHukamnama(JSON.stringify(validPayload));
  const htmlEn = hEn.getEl("ui-hukam-content").innerHTML;
  assert.ok(htmlEn.includes("Raag Sorath · Ang 608"), "English pill preserved");
  assert.ok(htmlEn.includes("Sorat&#39;h, Fifth Mehla, First House, Thi-Thukay:"), "English translation preserved & apostrophe safely escaped");
});

console.log(`\nSecurity Regression Summary: ${results.filter(r => r.status === "PASS").length}/${results.length} PASSED`);
