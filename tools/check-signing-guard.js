#!/usr/bin/env node
// Limited regression guard for the release workflows, NOT a complete security boundary.
// It catches common mistakes: a signing secret used outside the "sign-release" job of release.yml, or
// that job's certificate check, or publish-release's dependency on it, being removed or weakened.
// Usage: node tools/check-signing-guard.js            check .github
//        node tools/check-signing-guard.js --self-test  check the rules themselves
//
// Known bypasses. The guard does NOT detect:
// - Publishing: another workflow (or the test workflow) publishing an APK, or publish-release
//   replacing the checked APK before it is published.
// - Permissions: a workflow or job being given more access, such as "contents: write".
// - Tag checks: check-tag's tag, version or main-branch check being removed or bypassed, or
//   sign-release building something other than the commit that check-tag approved.
// - Fake tools: an earlier step replacing apksigner, aapt2 or the paths used to find them.
// - Hidden secrets: sign-release printing a secret in altered form (GitHub's log masking can miss it),
//   or the word "secrets" disguised with YAML escape codes.
// This list may not be complete, and a pull request can edit this file too. The real barriers are code
// review and the GitHub settings: the protected "release" environment that holds the secrets, its
// required reviewer, and the rules for v* tags and main.
"use strict";
const fs = require("fs");
const path = require("path");

const RELEASE_FILE = ".github/workflows/release.yml";
const SIGN_JOB = "sign-release";
const PUBLISH_JOB = "publish-release";
const RELEASE_JOBS = `check-tag: ${SIGN_JOB}: ${PUBLISH_JOB}:`;
const RELEASE_TRIGGER = 'push: tags: ["v*"]';
// ${{ secrets.X }} works inside comments of a "run" block too, so expressions are searched in the raw line
const SECRET_EXPR = /\bsecrets\s*[.[)]|\$\{\{[^}]*\bsecrets\b/i;
const ALLOWED_SECRET = /^\s+[A-Z0-9_]+: \$\{\{ secrets\.PROD_ANDROID_[A-Z0-9_]+ \}\}\s*$/;
const SIGNING_VAR = /\b(RELEASE_(STORE|KEY)_[A-Z]+|(PROD_)?ANDROID_KEY[A-Z0-9_]*)\b/;
// Job sign-release must end with exactly these steps (blank and comment lines are ignored), so the check
// cannot be removed, skipped or softened, and nothing can touch the APK between the check and the upload.
// A deliberate change to these steps in release.yml has to be made here too.
const VERIFY_AND_UPLOAD = String.raw`
      - name: Verify APK signature and certificate
        env:
          EXPECTED_CERT: 4cc320c388488605765c64d21ae4c912256b9ca269a0ec127667c3cd47298026
        run: |
          cp android/app/build/outputs/apk/release/app-release.apk PunjabiCalendar.apk
          TOOLS="$ANDROID_HOME/build-tools/34.0.0"
          PACKAGE="$("$TOOLS/aapt2" dump packagename PunjabiCalendar.apk)"
          if [ "$PACKAGE" != "com.punjabicalendar.app" ]; then
            echo "::error::Unexpected application ID '$PACKAGE'"
            exit 1
          fi
          "$TOOLS/apksigner" verify --verbose --print-certs --min-sdk-version 21 PunjabiCalendar.apk > signature.txt
          cat signature.txt
          for LINE in "Verified using v1 scheme (JAR signing): true" \
                      "Verified using v2 scheme (APK Signature Scheme v2): true" \
                      "Number of signers: 1" \
                      "Signer #1 certificate SHA-256 digest: $EXPECTED_CERT"; do
            if ! grep -Fqx "$LINE" signature.txt; then
              echo "::error::Signature check failed, expected: $LINE"
              exit 1
            fi
          done
      - name: Upload APK Artifact
        uses: actions/upload-artifact@ea165f8d65b6e75b540449e92b4886f43607fa02 # v4.6.2
        with:
          name: PunjabiCalendar-APK
          path: PunjabiCalendar.apk`.split("\n").slice(1).join("\n");

function checkFiles(files) {
  const problems = [];
  for (const [name, text] of Object.entries(files)) {
    const isRelease = name === RELEASE_FILE;
    const jobLines = {};
    const trigger = [];
    const jobKeys = [];
    const signRaw = [];
    let section = "";
    let job = "";
    text.split(/\r?\n/).forEach((raw, i) => {
      const add = (msg) => problems.push(`${name}:${i + 1}: ${msg}`);
      const line = raw.replace(/(^|\s)#.*$/, "").trimEnd();
      if (/^\S/.test(line)) { section = line.split(":")[0].replace(/["']/g, ""); job = ""; }
      else if (section === "on" && line) trigger.push(line.trim());
      if (section === "jobs") {
        const m = /^ {2}([^\s:]+):$/.exec(line);
        if (m) job = m[1];
        if (/^ {2}\S/.test(line)) jobKeys.push(line.trim());
        if (job) (jobLines[job] = jobLines[job] || []).push(line);
      }
      const inSignJob = isRelease && job === SIGN_JOB;
      if (inSignJob && raw.trim() && !/^\s*#/.test(raw)) signRaw.push(raw.trimEnd());
      // Each of these can let a job carry on after a failed command
      if (isRelease && /^\s*(- )?["']?(continue-on-error|defaults|shell)["']?\s*:/.test(line)) {
        add("continue-on-error, defaults and shell are not allowed here: a failed check must stop the release");
      }
      if ((/\bsecrets\b/i.test(line) || SECRET_EXPR.test(raw)) && !(inSignJob && ALLOWED_SECRET.test(raw))) {
        add(`secrets may only be used as "NAME: \${{ secrets.PROD_ANDROID_... }}" in job ${SIGN_JOB} of ${RELEASE_FILE}`);
      }
      if (SIGNING_VAR.test(raw) && !inSignJob) add(`signing setting outside job ${SIGN_JOB} of ${RELEASE_FILE}`);
      if (/\b(pull_request_target|workflow_run)\b/.test(line)) add("this trigger gives outside code access to secrets");
    });
    if (isRelease) {
      if (trigger.join(" ") !== RELEASE_TRIGGER) problems.push(`${name}: must run only on: ${RELEASE_TRIGGER}`);
      const sign = jobLines[SIGN_JOB] || [];
      if (!sign.includes("    environment: release")) problems.push(`${name}: job ${SIGN_JOB} must have "environment: release"`);
      if (!sign.includes("    needs: check-tag")) problems.push(`${name}: job ${SIGN_JOB} must have "needs: check-tag"`);
      if (jobKeys.join(" ") !== RELEASE_JOBS) problems.push(`${name}: jobs must be exactly: ${RELEASE_JOBS}`);
      const publish = jobLines[PUBLISH_JOB] || [];
      if (!publish.includes(`    needs: ${SIGN_JOB}`)) problems.push(`${name}: job ${PUBLISH_JOB} must have "needs: ${SIGN_JOB}"`);
      if (publish.some((l) => /^\s*(- )?["']?if["']?\s*:/.test(l))) {
        problems.push(`${name}: job ${PUBLISH_JOB} must not use "if:", which could run it after a failed ${SIGN_JOB}`);
      }
      if (!signRaw.join("\n").endsWith(`\n${VERIFY_AND_UPLOAD}`)) {
        problems.push(`${name}: job ${SIGN_JOB} must end with the unchanged production certificate check and APK upload`);
      }
      if ((text.match(/upload-artifact/g) || []).length !== 1) {
        problems.push(`${name}: only the checked APK may be uploaded`);
      }
    }
  }
  if (!files[RELEASE_FILE]) problems.push(`${RELEASE_FILE} is missing`);
  return problems;
}

function readWorkflowFiles(root) {
  const files = {};
  const walk = (dir) => {
    for (const e of fs.readdirSync(path.join(root, dir), { withFileTypes: true })) {
      const rel = `${dir}/${e.name}`;
      if (e.isDirectory()) walk(rel);
      else if (/\.ya?ml$/i.test(e.name)) files[rel] = fs.readFileSync(path.join(root, rel), "utf8").replace(/\r\n/g, "\n");
    }
  };
  walk(".github");
  return files;
}

function selfTest(real) {
  const BUILD = ".github/workflows/build-apk.yml";
  const edit = (file, from, to) => {
    if (!real[file].includes(from)) throw new Error(`Self-test is out of date: "${from}" not found in ${file}`);
    return { ...real, [file]: real[file].replace(from, () => to) };
  };
  const append = (file, extra) => ({ ...real, [file]: `${real[file].trimEnd()}\n${extra}\n` });
  const NEEDS_SIGN = `    needs: ${SIGN_JOB}\n`;
  const VERIFY_STEP = "      - name: Verify APK signature and certificate\n";
  const verifyBlock = real[RELEASE_FILE].slice(real[RELEASE_FILE].indexOf(VERIFY_STEP), real[RELEASE_FILE].indexOf("      - name: Upload APK Artifact"));
  // Third value: true = must be rejected; a text = must be rejected with that message
  const NO_NEEDS = `must have "needs: ${SIGN_JOB}"`;
  const NO_CHECK = "production certificate check";
  const GOES_ON = "a failed check must stop the release";
  const cases = [
    ["real workflows", real, false],
    ["secret in a test job", append(BUILD, "        env:\n          A: ${{ secrets.PROD_ANDROID_KEY_ALIAS }}"), true],
    ["old secret name in a test job", append(BUILD, "        env:\n          A: ${{ secrets.ANDROID_KEY_ALIAS }}"), true],
    ["secret in a run comment", append(BUILD, "      - run: |\n          # ${{ secrets.X }}"), true],
    ["bracket form", append(BUILD, "      - run: echo ${{ secrets['X'] }}"), true],
    ["all secrets at once", append(BUILD, "      - run: echo '${{ toJSON(secrets) }}'"), true],
    ["inherited secrets", append(BUILD, "  other:\n    uses: ./.github/workflows/x.yml\n    secrets: inherit"), true],
    ["signing variable in a test job", append(BUILD, "        env:\n          RELEASE_STORE_FILE: x"), true],
    ["secret in the publish job", append(RELEASE_FILE, "        env:\n          A: ${{ secrets.PROD_ANDROID_KEY_ALIAS }}"), true],
    ["secret printed in the sign job", edit(RELEASE_FILE, "run: gradle assembleRelease --no-daemon", "run: echo ${{ secrets.PROD_ANDROID_KEY_ALIAS }}"), true],
    ["environment removed", edit(RELEASE_FILE, "    environment: release", ""), true],
    ["other environment", edit(RELEASE_FILE, "    environment: release", "    environment: github-pages"), true],
    ["tag check skipped", edit(RELEASE_FILE, "    needs: check-tag", ""), true],
    ["release on branches", edit(RELEASE_FILE, '    tags: ["v*"]', '    tags: ["v*"]\n    branches: ["main"]'), true],
    ["release started by hand", edit(RELEASE_FILE, '    tags: ["v*"]', '    tags: ["v*"]\n  workflow_dispatch:'), true],
    ["pull_request_target", { ...real, ".github/workflows/x.yml": "on:\n  pull_request_target:\njobs:\n" }, true],
    ["secret in a new workflow", { ...real, ".github/workflows/x.yaml": "on: push\njobs:\n  a:\n    env:\n      A: ${{ secrets.X }}\n" }, true],
    ["release.yml deleted", Object.fromEntries(Object.entries(real).filter(([f]) => f !== RELEASE_FILE)), true],
    ["publish without needs", edit(RELEASE_FILE, NEEDS_SIGN, ""), NO_NEEDS],
    ["publish after check-tag only", edit(RELEASE_FILE, NEEDS_SIGN, "    needs: check-tag\n"), NO_NEEDS],
    ["publish even after a failure", edit(RELEASE_FILE, NEEDS_SIGN, `${NEEDS_SIGN}    if: always()\n`), 'must not use "if:"'],
    ["certificate check removed", edit(RELEASE_FILE, verifyBlock, ""), NO_CHECK],
    ["different certificate", edit(RELEASE_FILE, "EXPECTED_CERT: 4cc320c3", "EXPECTED_CERT: 00000000"), NO_CHECK],
    ["certificate line not checked", edit(RELEASE_FILE, '"Signer #1 certificate SHA-256 digest: $EXPECTED_CERT"', '"Number of signers: 1"'), NO_CHECK],
    ["failed check only prints a message", edit(RELEASE_FILE, "expected: $LINE\"\n              exit 1", "expected: $LINE\""), NO_CHECK],
    ["check step skipped", edit(RELEASE_FILE, VERIFY_STEP, `${VERIFY_STEP}        if: false\n`), NO_CHECK],
    ["check failure ignored", edit(RELEASE_FILE, VERIFY_STEP, `${VERIFY_STEP}        continue-on-error: true\n`), GOES_ON],
    ["shell that ignores errors", edit(RELEASE_FILE, "jobs:\n", "defaults:\n  run:\n    shell: bash {0}\njobs:\n"), GOES_ON],
    ["APK replaced after the check", edit(RELEASE_FILE, "      - name: Upload APK Artifact", "      - run: cp other.apk PunjabiCalendar.apk\n      - name: Upload APK Artifact"), NO_CHECK],
    ["upload before the check", edit(RELEASE_FILE, VERIFY_STEP, `      - uses: actions/upload-artifact@v4\n${VERIFY_STEP}`), "only the checked APK"],
    ["extra release job", append(RELEASE_FILE, "  other:\n    runs-on: ubuntu-latest"), "jobs must be exactly"]
  ];
  let failed = 0;
  for (const [label, files, shouldFail] of cases) {
    const problems = checkFiles(files);
    const ok = typeof shouldFail === "string" ? problems.some((p) => p.includes(shouldFail)) : (problems.length > 0) === shouldFail;
    if (!ok) failed++;
    console.log(`${ok ? "PASS" : "FAIL"}: ${label} is ${shouldFail ? "rejected" : "accepted"}`);
  }
  console.log(`${cases.length - failed}/${cases.length} self-tests passed`);
  return failed === 0;
}

const files = readWorkflowFiles(path.resolve(__dirname, ".."));
if (process.argv.includes("--self-test")) {
  process.exitCode = selfTest(files) ? 0 : 1;
} else {
  const problems = checkFiles(files);
  problems.forEach((p) => console.log(`::error::${p}`));
  if (!problems.length) {
    console.log(`OK: signing secrets are used only in job ${SIGN_JOB} of ${RELEASE_FILE}`);
    console.log(`OK: ${PUBLISH_JOB} needs ${SIGN_JOB}, which ends with the production certificate check`);
  }
  process.exitCode = problems.length ? 1 : 0;
}
