#!/usr/bin/env node
import { spawnSync } from 'node:child_process';
import { appendFileSync, existsSync, mkdirSync, watch } from 'node:fs';
import { join, resolve } from 'node:path';

const ROOT = resolve(import.meta.dirname, '..');
const LOG_FILE = join(ROOT, 'qa', 'reports', 'watch.log');
const IS_WIN = process.platform === 'win32';
mkdirSync(join(ROOT, 'qa', 'reports'), { recursive: true });

function log(msg) {
  const line = `[${new Date().toISOString()}] ${msg}`;
  console.log(line);
  appendFileSync(LOG_FILE, line + '\n');
}

const pending = new Set();
let timer = null;

function runTargeted() {
  const files = [...pending];
  pending.clear();
  const hasJs = files.some((f) => f.endsWith('.mjs') || f.endsWith('.json'));
  const hasAndroid = files.some((f) => f.endsWith('.kt') || f.endsWith('.java') || f.endsWith('.xml'));
  log(`Change detected (${files.slice(0, 3).join(', ')}${files.length > 3 ? '...' : ''})`);

  if (hasJs) {
    const res = spawnSync(process.execPath, ['--test', 'tests/*.test.mjs'], { cwd: ROOT, encoding: 'utf8', shell: IS_WIN });
    log(`Node tests: exit=${res.status}`);
  }
  if (hasAndroid) {
    const gradle = IS_WIN ? 'gradlew.bat' : './gradlew';
    const env = { ...process.env };
    if (!env.ANDROID_HOME && IS_WIN) {
      const sdk = join(process.env.LOCALAPPDATA || '', 'Android', 'Sdk');
      if (existsSync(sdk)) env.ANDROID_HOME = sdk;
    }
    const res = spawnSync(gradle, ['testDebugUnitTest', '--no-daemon'], { cwd: ROOT, env, encoding: 'utf8', shell: IS_WIN });
    log(`Android unit tests: exit=${res.status}`);
  }
}

for (const dir of ['app/src', 'kernel', 'tests']) {
  const full = join(ROOT, dir);
  if (!existsSync(full)) continue;
  watch(full, { recursive: true }, (_event, filename) => {
    if (!filename || filename.includes('build')) return;
    pending.add(`${dir}/${filename}`);
    clearTimeout(timer);
    timer = setTimeout(runTargeted, 1500);
  });
}

log('WaveGuard file-change QA monitor started. Watching app/src, kernel, tests...');
