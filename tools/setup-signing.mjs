#!/usr/bin/env node
// One-time setup of ThorControls' permanent signing key.
//
//   npm run setup-signing
//
// Creates the key OUTSIDE the project folder (so it can never be uploaded),
// with a random password, and prepares the 4 GitHub secrets the build needs.
// If the GitHub CLI (gh) is installed and signed in, it sets them for you;
// otherwise it writes them to a text file to paste into GitHub.
// Running it again never replaces an existing key.

import { spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const REPO = 'bartm6/ThorControls';
const SECRETS_URL = `https://github.com/${REPO}/settings/secrets/actions`;
const ALIAS = 'thor';
const dir = path.join(os.homedir(), 'ThorControls-signing');
const keystore = path.join(dir, 'thor-release.jks');
const passFile = path.join(dir, 'password.txt');
const secretsFile = path.join(dir, 'github-secrets.txt');

const tty = process.stdout.isTTY;
const c = (code) => (s) => (tty ? `\x1b[${code}m${s}\x1b[0m` : s);
const green = c('32'), red = c('31'), yellow = c('33'), bold = c('1');
const ok = (m) => console.log(green(`  ✓ ${m}`));
const warn = (m) => console.log(yellow(`  ! ${m}`));
function fail(m) { console.error(red(`\n✗ ${m}\n`)); process.exit(1); }

function findKeytool() {
  const exe = process.platform === 'win32' ? 'keytool.exe' : 'keytool';
  const candidates = [
    process.env.JAVA_HOME && path.join(process.env.JAVA_HOME, 'bin', exe),
    'C:\\Program Files\\Android\\Android Studio\\jbr\\bin\\keytool.exe',
    '/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool',
  ].filter(Boolean);
  for (const k of candidates) if (fs.existsSync(k)) return k;
  const onPath = spawnSync(exe, ['-help'], { encoding: 'utf8' });
  return onPath.error ? null : exe;
}

console.log(bold('\n> ThorControls signing key'));

// ------------------------------------------------------------ key
let password;
if (fs.existsSync(keystore)) {
  if (!fs.existsSync(passFile)) fail(`${keystore} exists but ${passFile} is missing. Restore it from your backup.`);
  password = fs.readFileSync(passFile, 'utf8').trim();
  ok(`Using your existing key: ${keystore}`);
} else {
  const keytool = findKeytool();
  if (!keytool) fail('keytool was not found. It comes with Java 17 / Android Studio; install one of them and try again.');
  fs.mkdirSync(dir, { recursive: true });
  password = crypto.randomBytes(24).toString('base64url');
  const r = spawnSync(keytool, ['-genkeypair', '-keystore', keystore, '-storetype', 'PKCS12',
    '-alias', ALIAS, '-keyalg', 'RSA', '-keysize', '3072', '-validity', '10000',
    '-storepass', password, '-keypass', password, '-dname', 'CN=ThorControls, O=bartm6'],
  { encoding: 'utf8' });
  if (r.status !== 0 || !fs.existsSync(keystore)) fail(`keytool failed:\n${r.stderr || r.stdout}`);
  fs.writeFileSync(passFile, password + '\n', { mode: 0o600 });
  ok(`Created a new key: ${keystore}`);
}

const secrets = {
  THOR_KEYSTORE_BASE64: fs.readFileSync(keystore).toString('base64'),
  THOR_KEYSTORE_PASSWORD: password,
  THOR_KEY_ALIAS: ALIAS,
  THOR_KEY_PASSWORD: password,
};

// ---------------------------------------------------- GitHub secrets
const gh = spawnSync('gh', ['auth', 'status'], { encoding: 'utf8' });
let setByCli = false;
if (!gh.error && gh.status === 0) {
  setByCli = true;
  for (const [name, value] of Object.entries(secrets)) {
    const r = spawnSync('gh', ['secret', 'set', name, '-R', REPO], { input: value, encoding: 'utf8' });
    if (r.status !== 0) { setByCli = false; warn(`gh could not set ${name}: ${(r.stderr || '').trim()}`); break; }
    ok(`Set GitHub secret ${name}`);
  }
}

if (setByCli) {
  if (fs.existsSync(secretsFile)) fs.rmSync(secretsFile);
} else {
  const text = [
    'Add these 4 secrets to GitHub, then delete this file.',
    `Open: ${SECRETS_URL}`,
    'For each one: New repository secret > Name (left of the =) > Secret (right of the =, everything) > Add secret.',
    '',
    ...Object.entries(secrets).map(([k, v]) => `${k}=${v}`),
    '',
  ].join(os.EOL);
  fs.writeFileSync(secretsFile, text, { mode: 0o600 });
  warn('GitHub CLI (gh) not installed or not signed in, so the secrets were written to a file:');
  console.log(`      ${secretsFile}`);
  console.log(`    Open it, add the 4 secrets at ${SECRETS_URL}, then delete the file.`);
}

console.log(bold('\n  IMPORTANT: back up this folder now (USB stick, password manager or cloud drive):'));
console.log(`      ${dir}`);
console.log('    Every ThorControls update must be signed with this key. If you lose it,');
console.log('    installed copies can never be updated again without uninstalling (losing settings).');
console.log('    Never put it in the project folder or on GitHub.\n');
console.log('  Then run "npm run deploy". Each deploy becomes a prerelease on GitHub.\n');
