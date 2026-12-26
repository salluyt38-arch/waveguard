#!/usr/bin/env node
import { execFileSync, spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';

const ROOT = resolve(import.meta.dirname, '..');
const REPORTS_DIR = join(ROOT, 'qa', 'reports');
const args = new Set(process.argv.slice(2));
const FAST = args.has('--fast');
const WITH_DEVICE = args.has('--device');
const IS_WIN = process.platform === 'win32';

mkdirSync(REPORTS_DIR, { recursive: true });

function ensureAndroidEnv() {
  if (process.env.ANDROID_HOME) return process.env;
  const candidates = IS_WIN
    ? [join(process.env.LOCALAPPDATA || '', 'Android', 'Sdk')]
    : [join(process.env.HOME || '', 'Android', 'Sdk'), join(process.env.HOME || '', 'Library', 'Android', 'sdk')];
  const found = candidates.find((p) => p && existsSync(p));
  return found ? { ...process.env, ANDROID_HOME: found } : process.env;
}

const ENV = ensureAndroidEnv();

function runCmd(cmd, cmdArgs, timeoutMs = 300_000) {
  const start = Date.now();
  const res = spawnSync(cmd, cmdArgs, {
    cwd: ROOT,
    env: ENV,
    encoding: 'utf8',
    timeout: timeoutMs,
    shell: IS_WIN && cmd.endsWith('.bat'),
    maxBuffer: 16 * 1024 * 1024,
  });
  return {
    code: res.status ?? (res.error ? 1 : 0),
    stdout: res.stdout || '',
    stderr: res.stderr || '',
    durationMs: Date.now() - start,
    error: res.error?.message || null,
  };
}

function walkFiles(dir, exts, out = []) {
  if (!existsSync(dir)) return out;
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === 'build' || entry.name === '.git' || entry.name === '.gradle') continue;
    const full = join(dir, entry.name);
    if (entry.isDirectory()) walkFiles(full, exts, out);
    else if (exts.some((e) => entry.name.endsWith(e))) out.push(full);
  }
  return out;
}

function runNodeTests() {
  const testFiles = readdirSync(join(ROOT, 'tests'))
    .filter((f) => f.endsWith('.test.mjs'))
    .map((f) => join('tests', f));
  const res = runCmd(process.execPath, ['--test', ...testFiles], 60_000);
  const combined = `${res.stdout}\n${res.stderr}`;
  const pass = Number(combined.match(/^# pass (\d+)/m)?.[1] ?? 0);
  const fail = Number(combined.match(/^# fail (\d+)/m)?.[1] ?? 0);
  const total = Number(combined.match(/^# tests (\d+)/m)?.[1] ?? pass + fail);
  return {
    name: 'Node Protocol & Session Tests',
    status: res.code === 0 ? 'PASS' : 'FAIL',
    durationMs: res.durationMs,
    total,
    passed: pass,
    failed: fail,
    details: res.code === 0 ? `${pass}/${total} passed` : combined.slice(-1200),
  };
}

function runGradleUnitTests() {
  const gradle = IS_WIN ? 'gradlew.bat' : './gradlew';
  const res = runCmd(gradle, ['testDebugUnitTest', '--no-daemon'], 300_000);
  const resultsDir = join(ROOT, 'app', 'build', 'test-results', 'testDebugUnitTest');
  let total = 0, failures = 0, errors = 0, skipped = 0;
  if (existsSync(resultsDir)) {
    for (const file of readdirSync(resultsDir).filter((f) => f.endsWith('.xml'))) {
      const xml = readFileSync(join(resultsDir, file), 'utf8');
      total += Number(xml.match(/tests="(\d+)"/)?.[1] ?? 0);
      failures += Number(xml.match(/failures="(\d+)"/)?.[1] ?? 0);
      errors += Number(xml.match(/errors="(\d+)"/)?.[1] ?? 0);
      skipped += Number(xml.match(/skipped="(\d+)"/)?.[1] ?? 0);
    }
  }
  const failed = failures + errors;
  return {
    name: 'Android Unit Tests (testDebugUnitTest)',
    status: res.code === 0 && failed === 0 ? 'PASS' : 'FAIL',
    durationMs: res.durationMs,
    total,
    passed: Math.max(0, total - failed - skipped),
    failed,
    skipped,
    details: res.code === 0 ? `${total - failed}/${total} passed` : (res.stderr || res.stdout).slice(-1200),
  };
}

function runAndroidLint() {
  if (FAST) {
    return { name: 'Android Release Lint (lintRelease)', status: 'SKIPPED', durationMs: 0, errors: 0, warnings: 0, details: 'Skipped in --fast mode' };
  }
  const gradle = IS_WIN ? 'gradlew.bat' : './gradlew';
  const res = runCmd(gradle, ['lintRelease', '--no-daemon'], 300_000);
  const reportPath = join(ROOT, 'app', 'build', 'intermediates', 'lint_intermediate_text_report', 'release', 'lintReportRelease', 'lint-results-release.txt');
  let errors = 0, warnings = 0, summaryLines = [];
  if (existsSync(reportPath)) {
    const txt = readFileSync(reportPath, 'utf8');
    const counts = txt.match(/(\d+)\s+errors?,\s+(\d+)\s+warnings?/);
    if (counts) {
      errors = Number(counts[1]);
      warnings = Number(counts[2]);
    }
    summaryLines = txt.split(/\r?\n/).filter((l) => /:\s+(Error|Warning):/.test(l)).slice(0, 15);
  }
  return {
    name: 'Android Release Lint (lintRelease)',
    status: res.code === 0 && errors === 0 ? 'PASS' : 'FAIL',
    durationMs: res.durationMs,
    errors,
    warnings,
    findings: summaryLines,
    details: `${errors} errors, ${warnings} warnings`,
  };
}

function runStaticAudit() {
  const start = Date.now();
  const defects = [];
  const srcFiles = [
    ...walkFiles(join(ROOT, 'app', 'src', 'main'), ['.kt', '.java']),
    ...walkFiles(join(ROOT, 'kernel'), ['.kt', '.java', '.mjs']),
  ];
  const testFiles = [
    ...walkFiles(join(ROOT, 'app', 'src', 'test'), ['.kt', '.java']),
    ...walkFiles(join(ROOT, 'app', 'src', 'androidTest'), ['.kt', '.java']),
    ...walkFiles(join(ROOT, 'tests'), ['.mjs']),
  ];
  const testNames = new Set(testFiles.map((f) => f.toLowerCase()));

  // 1. Check TODO/FIXME/HACK
  for (const file of srcFiles) {
    const content = readFileSync(file, 'utf8');
    const lines = content.split(/\r?\n/);
    lines.forEach((line, idx) => {
      if (/\b(TODO|FIXME|XXX|HACK)\b/i.test(line)) {
        defects.push({
          id: `DEBT-${defects.length + 1}`,
          severity: 'P3',
          category: 'tech-debt',
          file: relative(ROOT, file).replace(/\\/g, '/'),
          line: idx + 1,
          message: line.trim().slice(0, 120),
        });
      }
    });
    // 2. Duplicate mapOf string keys check within each mapOf(...) block
    for (const block of content.matchAll(/mapOf\(([\s\S]*?)\)/g)) {
      const blockText = block[1];
      const mapMatches = [...blockText.matchAll(/"([^"]+)"\s+to\s+"[^"]+"/g)];
      if (mapMatches.length <= 5) continue;
      const seen = new Set();
      for (const m of mapMatches) {
        const k = m[1];
        if (seen.has(k)) {
          const lineNo = content.slice(0, block.index + m.index).split(/\r?\n/).length;
          defects.push({
            id: `DUP-${defects.length + 1}`,
            severity: 'P2',
            category: 'duplicate-code',
            file: relative(ROOT, file).replace(/\\/g, '/'),
            line: lineNo,
            message: `Duplicate map key "${k}" inside mapOf(...)`,
          });
        } else {
          seen.add(k);
        }
      }
    }
  }

  // 3. Check test coverage gaps for core logic modules
  const coreModules = srcFiles.filter((f) =>
    /skydive[\\/](LocalAgent|VisionAgent|VisionSession|BackgroundWebAgent|SkydiveCalls|SkydiveWindows|SkydiveGesture)\.kt$|app[\\/](VisionConfig|CommandHistory|ChatLogin)\.kt$/.test(f)
  );
  const missingTests = [];
  for (const mod of coreModules) {
    const base = mod.split(/[\\/]/).pop().replace(/\.(kt|java|mjs)$/, '').toLowerCase();
    const hasTest = [...testNames].some((t) => t.includes(base));
    if (!hasTest) {
      const rel = relative(ROOT, mod).replace(/\\/g, '/');
      missingTests.push(rel);
      defects.push({
        id: `GAP-${defects.length + 1}`,
        severity: 'P2',
        category: 'missing-tests',
        file: rel,
        line: 1,
        message: `Core module has no dedicated unit or instrumentation test`,
      });
    }
  }

  return {
    name: 'Static Audit & Coverage Gap Scan',
    status: 'PASS',
    durationMs: Date.now() - start,
    sourceFiles: srcFiles.length,
    testFiles: testFiles.length,
    missingTestModules: missingTests,
    defects,
  };
}

function runAdbRuntimeCheck() {
  const adb = join(ENV.ANDROID_HOME || '', 'platform-tools', IS_WIN ? 'adb.exe' : 'adb');
  if (!ENV.ANDROID_HOME || !existsSync(adb)) {
    return { name: 'ADB Runtime & Crash Monitor', status: 'SKIPPED', durationMs: 0, details: 'ANDROID_HOME/adb not found' };
  }
  try {
    const out = execFileSync(adb, ['devices'], { encoding: 'utf8', timeout: 8000 });
    const devices = out.split(/\r?\n/).slice(1).filter((l) => /\tdevice$/.test(l.trim()));
    if (devices.length === 0) {
      return { name: 'ADB Runtime & Crash Monitor', status: 'SKIPPED', durationMs: 0, details: 'No ADB device connected' };
    }
    const serial = devices[0].trim().split(/\s+/)[0];
    const logcat = execFileSync(adb, ['-s', serial, 'logcat', '-d', '-t', '500'], { encoding: 'utf8', timeout: 10000 });
    const crashes = logcat.split(/\r?\n/).filter((l) => /FATAL EXCEPTION|ANR in|OutOfMemoryError|AndroidRuntime.*com\.waveguard/.test(l));
    let deviceTestStatus = 'SKIPPED (pass --device to run)';
    if (WITH_DEVICE) {
      const gradle = IS_WIN ? 'gradlew.bat' : './gradlew';
      const tRes = runCmd(gradle, ['connectedDebugAndroidTest', '--no-daemon'], 300_000);
      deviceTestStatus = tRes.code === 0 ? 'PASS' : 'FAIL';
    }
    return {
      name: 'ADB Runtime & Crash Monitor',
      status: crashes.length === 0 && deviceTestStatus !== 'FAIL' ? 'PASS' : 'FAIL',
      devices: devices.length,
      crashes: crashes.slice(0, 20),
      deviceTests: deviceTestStatus,
      details: `${devices.length} device(s), ${crashes.length} crash/ANR lines, instrumentation: ${deviceTestStatus}`,
    };
  } catch (e) {
    return { name: 'ADB Runtime & Crash Monitor', status: 'SKIPPED', durationMs: 0, details: e.message };
  }
}

// Execute QA Pipeline
const timestamp = new Date().toISOString();
const dateStr = timestamp.slice(0, 10);

const nodeTests = runNodeTests();
const unitTests = runGradleUnitTests();
const lint = runAndroidLint();
const audit = runStaticAudit();
const adb = runAdbRuntimeCheck();

const defects = [...audit.defects];
if (nodeTests.status === 'FAIL') {
  defects.unshift({ id: 'TEST-NODE', severity: 'P0', category: 'test-failure', file: 'tests/', line: 1, message: nodeTests.details });
}
if (unitTests.status === 'FAIL') {
  defects.unshift({ id: 'TEST-UNIT', severity: 'P0', category: 'test-failure', file: 'app/src/test/', line: 1, message: unitTests.details });
}
if (lint.status === 'FAIL') {
  defects.unshift({ id: 'LINT-ERR', severity: 'P0', category: 'build-lint', file: 'app/src/main/AndroidManifest.xml', line: 1, message: `lintRelease failed: ${lint.details}` });
}
if (adb.status === 'FAIL') {
  defects.unshift({ id: 'ADB-CRASH', severity: 'P0', category: 'runtime-crash', file: 'logcat', line: 1, message: adb.details });
}

const overallStatus = [nodeTests, unitTests, lint, adb].some((s) => s.status === 'FAIL') ? 'FAIL' : 'PASS';
const report = {
  project: 'WaveGuard',
  timestamp,
  mode: FAST ? 'fast' : WITH_DEVICE ? 'full+device' : 'standard',
  overallStatus,
  suites: { nodeTests, unitTests, lint, audit: { ...audit, defects: undefined }, adb },
  summary: {
    p0: defects.filter((d) => d.severity === 'P0').length,
    p1: defects.filter((d) => d.severity === 'P1').length,
    p2: defects.filter((d) => d.severity === 'P2').length,
    p3: defects.filter((d) => d.severity === 'P3').length,
    totalDefects: defects.length,
  },
  defects,
};

writeFileSync(join(REPORTS_DIR, 'latest.json'), JSON.stringify(report, null, 2));

const md = [
  `# WaveGuard Daily Quality Report — ${dateStr}`,
  ``,
  `- **Timestamp**: ${timestamp}`,
  `- **Overall Status**: **${overallStatus}**`,
  `- **Mode**: ${report.mode}`,
  ``,
  `## Test & Verification Suites`,
  `| Suite | Status | Duration | Details |`,
  `| --- | --- | --- | --- |`,
  `| ${nodeTests.name} | ${nodeTests.status} | ${nodeTests.durationMs}ms | ${nodeTests.details} |`,
  `| ${unitTests.name} | ${unitTests.status} | ${unitTests.durationMs}ms | ${unitTests.details} |`,
  `| ${lint.name} | ${lint.status} | ${lint.durationMs}ms | ${lint.details} |`,
  `| ${adb.name} | ${adb.status} | ${adb.durationMs}ms | ${adb.details} |`,
  ``,
  `## Defect Priority Summary`,
  `- **P0 (Critical / Build / Test Failure)**: ${report.summary.p0}`,
  `- **P1 (High)**: ${report.summary.p1}`,
  `- **P2 (Medium / Gaps / Duplicates)**: ${report.summary.p2}`,
  `- **P3 (Low / Tech Debt)**: ${report.summary.p3}`,
  ``,
  `## Active Findings`,
  ...(defects.length === 0
    ? ['No defects detected.']
    : defects.map((d) => `- **[${d.severity}] ${d.id}** (\`${d.category}\`) \`${d.file}:${d.line}\` — ${d.message}`)),
  ``,
].join('\n');

writeFileSync(join(REPORTS_DIR, `daily-${dateStr}.md`), md);

// Inject latest report into dashboard.html if present
const dashPath = join(ROOT, 'qa', 'dashboard.html');
if (existsSync(dashPath)) {
  let html = readFileSync(dashPath, 'utf8');
  html = html.replace(
    /\/\*__QA_DATA_START__\*\/[\s\S]*?\/\*__QA_DATA_END__\*\//,
    `/*__QA_DATA_START__*/window.__QA_REPORT__ = ${JSON.stringify(report)};/*__QA_DATA_END__*/`
  );
  writeFileSync(dashPath, html);
}

console.log(`[WaveGuard QA] Overall: ${overallStatus} | Node: ${nodeTests.status} | Unit: ${unitTests.status} | Lint: ${lint.status} | ADB: ${adb.status} | Defects: P0=${report.summary.p0} P1=${report.summary.p1} P2=${report.summary.p2} P3=${report.summary.p3}`);
process.exit(overallStatus === 'FAIL' ? 1 : 0);
