#!/usr/bin/env node
// Builds the calendar feeds (Google Calendar / iPhone / Outlook) from the same astronomy code the app uses.
// Usage: node tools/gen-ics.js [outDir] [firstYear] [lastYear]
// Default: calendar/  (last year … 9 years ahead)
"use strict";
const fs = require("fs");
const path = require("path");

const root = path.resolve(__dirname, "..");
const html = fs.readFileSync(path.join(root, "index.html"), "utf8");
const a = html.indexOf("// === Data ===");
const b = html.indexOf("// === State ===");
if (a < 0 || b < 0 || b <= a) throw new Error("Could not find the calendar code in index.html");
const api = new Function(html.slice(a, b) + "\nreturn { DESI_MONTHS, gregorianToNanakshahi, getEventsForDate };")();

const nowYear = new Date().getUTCFullYear();
const outDir = path.resolve(root, process.argv[2] || "calendar");
const y0 = Number(process.argv[3]) || nowYear - 1;
const y1 = Number(process.argv[4]) || nowYear + 9;
const stamp = `${nowYear}0101T000000Z`;

function esc(t) {
  // "\\;" — a bare "\;" in a JS string is just ";", so semicolons were never escaped
  return String(t).replace(/\\/g, "\\\\").replace(/;/g, "\\;").replace(/,/g, "\\,").replace(/\r?\n/g, "\\n");
}
// RFC 5545: lines longer than 75 octets are folded (never inside a UTF-8 character)
function fold(line) {
  const out = [];
  let cur = "";
  let bytes = 0;
  for (const ch of line) {
    const n = Buffer.byteLength(ch, "utf8");
    if (bytes + n > (out.length ? 74 : 75)) {
      out.push(cur);
      cur = "";
      bytes = 0;
    }
    cur += ch;
    bytes += n;
  }
  out.push(cur);
  return out.join("\r\n ");
}
const pad = (n) => String(n).padStart(2, "0");
const ymd = (y, m, d) => `${y}${pad(m + 1)}${pad(d)}`;

function build(lang, full) {
  const isEn = lang === "en";
  const name = isEn ? "Punjabi Calendar (Nanakshahi)" : "ਪੰਜਾਬੀ ਕੈਲੰਡਰ (ਨਾਨਕਸ਼ਾਹੀ)";
  const desc = isEn
    ? "Gurpurabs, Punjabi festivals and Sangrand" + (full ? ", Puranmashi and Massya" : "") + " — Punjabi Calendar by japnoordev"
    : "ਗੁਰਪੁਰਬ, ਪੰਜਾਬੀ ਤਿਉਹਾਰ ਤੇ ਸੰਗਰਾਂਦ" + (full ? ", ਪੂਰਨਮਾਸ਼ੀ ਤੇ ਮੱਸਿਆ" : "") + " — ਪੰਜਾਬੀ ਕੈਲੰਡਰ (japnoordev)";
  const lines = [
    "BEGIN:VCALENDAR",
    "VERSION:2.0",
    "PRODID:-//japnoordev//Punjabi Calendar//EN",
    "CALSCALE:GREGORIAN",
    "METHOD:PUBLISH",
    `X-WR-CALNAME:${esc(name)}`,
    `X-WR-CALDESC:${esc(desc)}`,
    "REFRESH-INTERVAL;VALUE=DURATION:P1D",
    "X-PUBLISHED-TTL:P1D"
  ];
  let count = 0;
  for (let y = y0; y <= y1; y++) {
    for (let m = 0; m < 12; m++) {
      const dim = new Date(Date.UTC(y, m + 1, 0)).getUTCDate();
      for (let d = 1; d <= dim; d++) {
        const evs = api.getEventsForDate(y, m, d);
        if (!evs.length) continue;
        const ns = api.gregorianToNanakshahi(y, m, d);
        const dm = api.DESI_MONTHS[ns.nsMonthIdx];
        const desiTxt = isEn ? `${ns.nsDay} ${dm.en} ${ns.nsYear} Nanakshahi` : `${ns.nsDay} ${dm.pa} ${ns.nsYear} ਨਾਨਕਸ਼ਾਹੀ`;
        const next = new Date(Date.UTC(y, m, d + 1));
        for (const ev of evs) {
          if (!full && (ev.type === "puranmashi" || ev.type === "massya")) continue;
          lines.push(
            "BEGIN:VEVENT",
            `UID:${ymd(y, m, d)}-${ev.id}@punjabi-calendar.japnoordev`,
            `DTSTAMP:${stamp}`,
            `DTSTART;VALUE=DATE:${ymd(y, m, d)}`,
            `DTEND;VALUE=DATE:${ymd(next.getUTCFullYear(), next.getUTCMonth(), next.getUTCDate())}`,
            `SUMMARY:${esc(`${ev.icon} ${isEn ? ev.en : ev.pa}`)}`,
            `DESCRIPTION:${esc(`${isEn ? ev.enDesc : ev.paDesc}\n${desiTxt}`)}`,
            `CATEGORIES:${ev.type}`,
            "TRANSP:TRANSPARENT",
            "END:VEVENT"
          );
          count++;
        }
      }
    }
  }
  lines.push("END:VCALENDAR");
  return { text: lines.map(fold).join("\r\n") + "\r\n", count };
}

fs.mkdirSync(outDir, { recursive: true });
for (const lang of ["pa", "en"]) {
  for (const full of [false, true]) {
    const file = path.join(outDir, `punjabi-calendar-${lang}${full ? "-full" : ""}.ics`);
    const { text, count } = build(lang, full);
    fs.writeFileSync(file, text);
    console.log(`${path.relative(root, file)}: ${count} events (${y0}–${y1}), ${(text.length / 1024).toFixed(0)} KB`);
  }
}
