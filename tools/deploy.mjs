#!/usr/bin/env node
// ThorControls deploy: check the project, raise the version, commit and push to
// GitHub. GitHub then builds the APK and publishes it as a prerelease.
// No npm dependencies.
//
//   npm run deploy                     check + bump version + commit + push
//   npm run deploy -- -m "message"     same, with your own commit message
//   npm run bump                       only raise versionName (x.y.Z+1) and versionCode
//   --skip-build                       skip the local Gradle build check
//   --no-bump                          keep the current version (no new prerelease)
//
// Full releases: GitHub > Actions > "Publish full release" > Run workflow.

import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const REPO_URL = 'https://github.com/bartm6/ThorControls.git';
const ACTIONS_URL = 'https://github.com/bartm6/ThorControls/actions';
const RELEASES_URL = 'https://github.com/bartm6/ThorControls/releases';
const GRADLE_FILE = 'app/build.gradle';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
process.chdir(root);

const args = process.argv.slice(2);
const flag = (name) => args.includes(name);
const option = (...names) => {
  for (const n of names) {
    const i = args.indexOf(n);
    if (i !== -1 && i + 1 < args.length) return args[i + 1];
  }
  return null;
};

const c = (code) => (s) => (process.stdout.isTTY ? `\x1b[${code}m${s}\x1b[0m` : s);
const green = c('32'), red = c('31'), yellow = c('33'), bold = c('1');
const step = (msg) => console.log(bold(`\n> ${msg}`));
const ok = (msg) => console.log(green(`  ✓ ${msg}`));
const warn = (msg) => console.log(yellow(`  ! ${msg}`));
function fail(msg) {
  console.error(red(`\n✗ ${msg}\n`));
  process.exit(1);
}

/** Run git quietly; returns {code, out}. */
function gitTry(...a) {
  const r = spawnSync('git', a, { encoding: 'utf8' });
  if (r.error) return { code: 127, out: '' };
  return { code: r.status, out: (r.stdout || '').trim(), err: (r.stderr || '').trim() };
}
/** Run git with visible output; stops the deploy on failure. */
function git(...a) {
  const r = spawnSync('git', a, { stdio: 'inherit' });
  if (r.status !== 0) fail(`git ${a.join(' ')} failed.`);
}

function readVersion() {
  const gradle = fs.readFileSync(GRADLE_FILE, 'utf8');
  const name = gradle.match(/^\s*versionName\s+'([^']+)'/m);
  const code = gradle.match(/^\s*versionCode\s+(\d+)/m);
  if (!name || !code) fail(`Could not read versionName/versionCode from ${GRADLE_FILE}.`);
  return { name: name[1], code: Number(code[1]), gradle };
}

/** Raise versionName x.y.Z by one and versionCode by one. Returns the new version. */
function bumpVersion() {
  const v = readVersion();
  if (!/^\d+\.\d+\.\d+$/.test(v.name)) fail(`versionName '${v.name}' is not x.y.z`);
  const parts = v.name.split('.').map(Number);
  parts[2] += 1;
  const next = parts.join('.');
  const updated = v.gradle
    .replace(/^(\s*versionName\s+)'[^']+'/m, `$1'${next}'`)
    .replace(/^(\s*versionCode\s+)\d+/m, `$1${v.code + 1}`);
  fs.writeFileSync(GRADLE_FILE, updated);
  ok(`Version ${v.name} (${v.code}) -> ${next} (${v.code + 1})`);
  return { name: next, code: v.code + 1 };
}

if (flag('--bump')) {
  bumpVersion();
  process.exit(0);
}

const skipBuild = flag('--skip-build');
const noBump = flag('--no-bump');

// --------------------------------------------------------- 1. git setup
step('Checking Git');
if (gitTry('--version').code !== 0)
  fail('Git is not installed. Install it from https://git-scm.com/download/win and restart VS Code.');

if (!fs.existsSync('.git')) {
  if (gitTry('init', '-b', 'main').code !== 0) {
    git('init');
    git('symbolic-ref', 'HEAD', 'refs/heads/main');
  }
  ok('Created a local Git repository');
}

let remote = gitTry('remote', 'get-url', 'origin');
if (remote.code !== 0) {
  git('remote', 'add', 'origin', REPO_URL);
  remote = { out: REPO_URL };
  ok(`Linked to ${REPO_URL}`);
} else {
  ok(`Remote: ${remote.out}`);
}

if (!gitTry('config', 'user.name').out || !gitTry('config', 'user.email').out)
  fail('Git does not know who you are yet. Run these once (with your own details):\n' +
    '    git config --global user.name "Your Name"\n' +
    '    git config --global user.email "you@example.com"');

const branch = gitTry('symbolic-ref', '--short', 'HEAD').out;
if (branch !== 'main') fail(`You are on branch '${branch}'. Switch to main first: git checkout main`);
if (fs.existsSync('.git/rebase-merge') || fs.existsSync('.git/rebase-apply') || fs.existsSync('.git/MERGE_HEAD'))
  fail('A merge/rebase is in progress. Finish it or run: git rebase --abort');
ok('On branch main');

// ------------------------------------------------------- 2. project checks
step('Checking the project');
const version = readVersion();
ok(`Version ${version.name} (code ${version.code})`);

for (const f of ['.github/workflows/build-apk.yml', 'gradlew', 'gradlew.bat',
  'gradle/wrapper/gradle-wrapper.jar', 'gradle/wrapper/gradle-wrapper.properties',
  'settings.gradle', GRADLE_FILE, 'app/src/main/AndroidManifest.xml']) {
  if (!fs.existsSync(f)) fail(`Missing ${f}. GitHub can't build without it.`);
}
ok('Build files and GitHub workflow present');

// Every Java file must declare the package that matches its folder
// (catches leftovers like an old com/thor/refreshrate folder).
const javaRoot = 'app/src/main/java';
const badPackages = [];
(function walk(dir) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walk(p);
    else if (e.name.endsWith('.java')) {
      const expected = path.relative(javaRoot, dir).split(path.sep).join('.');
      const m = fs.readFileSync(p, 'utf8').match(/^\s*package\s+([\w.]+)\s*;/m);
      if (!m || m[1] !== expected) badPackages.push(path.relative(root, p));
    }
  }
})(javaRoot);
if (badPackages.length) fail('These Java files are in the wrong folder for their package:\n    ' +
  badPackages.join('\n    '));
const namespace = version.gradle.match(/^\s*namespace\s+'([^']+)'/m)?.[1];
if (namespace) {
  const appDir = path.join(javaRoot, ...namespace.split('.'));
  if (!fs.existsSync(appDir))
    fail(`No source folder for namespace ${namespace} (expected ${appDir.split(path.sep).join('/')}).`);
  // Anything outside the app's own package is a leftover (e.g. com/thor/refreshrate).
  const outside = [];
  (function walk(dir) {
    for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
      const p = path.join(dir, e.name);
      if (p === appDir) continue;
      if (e.isDirectory()) walk(p);
      else if (e.name.endsWith('.java')) outside.push(path.relative(root, p).split(path.sep).join('/'));
    }
  })(javaRoot);
  if (outside.length) fail(`These Java files are outside the app package ${namespace}:\n    ` +
    outside.join('\n    ') + '\n  Delete that old folder, then deploy again.');
}
ok('Java packages match their folders');

// Never upload signing keys or local machine settings.
const candidates = [
  ...gitTry('ls-files').out.split('\n'),
  ...gitTry('ls-files', '--others', '--exclude-standard').out.split('\n'),
].filter(Boolean);
const secret = candidates.filter((f) => /(\.jks|\.keystore|\.p12|\.pem|(^|\/)local\.properties|(^|\/)\.env)$/i.test(f));
if (secret.length) fail('Refusing to upload private files:\n    ' + secret.join('\n    ') +
  '\n  Move them out of the project folder (they are covered by .gitignore once moved back).');
ok('No signing keys or private files will be uploaded');

// Never upload archives, builds, diagnostic reports or anything big.
const junk = candidates.filter((f) => /\.(zip|7z|rar|apk|aab)$|(^|\/)[\w.-]*report[\w.-]*\.txt$/i.test(f)
  || (fs.existsSync(f) && fs.statSync(f).size > 5 * 1024 * 1024));
if (junk.length) fail('Refusing to upload these files (archives, APKs, reports or over 5 MB):\n    '
  + junk.join('\n    ') + '\n  Remove them from Git with:  git rm --cached "<file>"   (the file stays in your folder)');
ok('No archives, reports or large files');

// ---------------------------------------------------- 3. local build check
function findSdk() {
  const home = os.homedir();
  const options = [process.env.ANDROID_HOME, process.env.ANDROID_SDK_ROOT,
    process.env.LOCALAPPDATA && path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk'),
    path.join(home, 'Library', 'Android', 'sdk'), path.join(home, 'Android', 'Sdk')];
  return options.find((d) => d && fs.existsSync(path.join(d, 'platforms', 'android-35', 'android.jar')));
}
step('Local build check');
if (skipBuild) {
  warn('Skipped (--skip-build). GitHub will still build it.');
} else {
  const sdk = findSdk();
  const java = spawnSync('java', ['-version'], { encoding: 'utf8' });
  if (!sdk || java.error) {
    warn(`${!sdk ? 'Android SDK 35' : 'Java 17'} not found on this PC, so the local build is skipped.`);
    warn('GitHub will build it; install Android Studio once if you want errors caught before pushing.');
  } else {
    const isWin = process.platform === 'win32';
    if (!isWin) fs.chmodSync('gradlew', 0o755);
    const gradleArgs = ['--no-daemon', ':app:assembleDebug'];
    const env = { ...process.env, ANDROID_HOME: sdk };
    // .bat files need cmd.exe on Windows; calling it directly avoids Node's
    // "args with shell: true" deprecation warning.
    const r = isWin
      ? spawnSync(process.env.ComSpec || 'cmd.exe', ['/d', '/c', 'gradlew.bat', ...gradleArgs],
        { stdio: 'inherit', env })
      : spawnSync('./gradlew', gradleArgs, { stdio: 'inherit', env });
    if (r.status !== 0) fail('Local build failed. Fix the errors above, then run deploy again (nothing was uploaded).');
    ok('Builds locally');
  }
}

// ----------------------------------------------------- 4. commit and sync
step('Saving your changes');
const fetched = gitTry('fetch', 'origin');
if (fetched.code !== 0) fail(`Could not reach GitHub:\n  ${fetched.err}\n  Check your internet connection and that the repo exists.`);
const remoteHasMain = gitTry('rev-parse', '--verify', '--quiet', 'refs/remotes/origin/main').code === 0;
const hasLocalCommit = gitTry('rev-parse', '--verify', '--quiet', 'HEAD').code === 0;

if (remoteHasMain && !hasLocalCommit) {
  // First deploy from this folder into a repo that already has files (e.g. a
  // web upload): adopt GitHub's history, keep this folder's files as the truth.
  git('reset', '--quiet', '--mixed', 'origin/main');
  ok('Connected to the existing GitHub history');
}

git('add', '-A');
const staged = gitTry('diff', '--cached', '--quiet').code !== 0;
let published = version.name;
if (staged) {
  console.log(gitTry('status', '--short').out.split('\n').map((l) => '    ' + l).join('\n'));
  if (!noBump) {
    // Every deploy gets its own version, so GitHub can publish it as a new
    // prerelease and the in-app updater sees it as newer. Skip numbers GitHub
    // already has (e.g. after build.gradle was overwritten with an older one).
    published = bumpVersion().name;
    while (gitTry('ls-remote', '--tags', 'origin', `refs/tags/v${published}`).out !== '') {
      warn(`v${published} already exists on GitHub, so taking the next number`);
      published = bumpVersion().name;
    }
    git('add', GRADLE_FILE);
  }
  const message = option('-m', '--message')
    || (noBump ? `Update ThorControls (still v${published})` : `ThorControls v${published}`);
  git('commit', '--quiet', '-m', message);
  ok(`Committed: "${message}"`);
} else {
  ok('No new file changes');
}

if (remoteHasMain && gitTry('merge-base', '--is-ancestor', 'origin/main', 'HEAD').code !== 0) {
  // GitHub has commits you don't have locally (e.g. an edit on the website).
  const r = gitTry('pull', '--rebase', '--quiet', 'origin', 'main');
  if (r.code !== 0) {
    gitTry('rebase', '--abort');
    fail('GitHub has changes that conflict with yours. Nothing was uploaded.\n' +
      '  Open the Source Control panel in VS Code, run "git pull origin main", resolve the conflicts, then deploy again.');
  }
  ok('Merged newer changes from GitHub');
}

// ------------------------------------------------------------- 5. push
step('Uploading to GitHub');
const ahead = !remoteHasMain || gitTry('rev-list', '--count', 'origin/main..HEAD').out !== '0';
if (!ahead) {
  ok('GitHub already has everything. Nothing to deploy.');
  process.exit(0);
}
git('push', '-u', 'origin', 'main');
ok('Pushed to main');

const tagTaken = (noBump || !staged)
  && gitTry('ls-remote', '--tags', 'origin', `refs/tags/v${published}`).out !== '';
console.log(`\n  GitHub is now building v${published} (about 5 minutes).`);
if (tagTaken) warn(`v${published} already exists on GitHub, so this build won't become a new prerelease.`);
console.log(`  Watch it:     ${ACTIONS_URL}`);
console.log(`  Prereleases:  ${RELEASES_URL}`);
console.log('  Happy with a build? Actions > "Publish full release" > Run workflow.\n');
