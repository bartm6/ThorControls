#!/usr/bin/env node
// ThorControls deploy: check the project, commit, push to GitHub (which builds
// the APK), and optionally tag a release. No npm dependencies.
//
//   npm run deploy                     check + commit + push (test APK in Actions)
//   npm run deploy -- -m "message"     same, with your own commit message
//   npm run release                    deploy + tag v<versionName> (publishes a Release)
//   npm run bump                       raise versionName (x.y.Z+1) and versionCode
//   add --skip-build to skip the local Gradle build check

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

// ------------------------------------------------------------------ bump
if (flag('--bump')) {
  const v = readVersion();
  const parts = v.name.split('.').map(Number);
  if (parts.some(Number.isNaN)) fail(`versionName '${v.name}' is not x.y.z`);
  parts[parts.length - 1] += 1;
  const next = parts.join('.');
  const updated = v.gradle
    .replace(/^(\s*versionName\s+)'[^']+'/m, `$1'${next}'`)
    .replace(/^(\s*versionCode\s+)\d+/m, `$1${v.code + 1}`);
  fs.writeFileSync(GRADLE_FILE, updated);
  ok(`Version ${v.name} (${v.code}) -> ${next} (${v.code + 1})`);
  console.log('  Now run: npm run release');
  process.exit(0);
}

const release = flag('--release');
const skipBuild = flag('--skip-build');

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
    const gradlew = isWin ? 'gradlew.bat' : './gradlew';
    if (!isWin) fs.chmodSync('gradlew', 0o755);
    const r = spawnSync(gradlew, ['--no-daemon', ':app:assembleDebug'], {
      stdio: 'inherit', shell: isWin, env: { ...process.env, ANDROID_HOME: sdk },
    });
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
if (staged) {
  console.log(gitTry('status', '--short').out.split('\n').map((l) => '    ' + l).join('\n'));
  const message = option('-m', '--message') || `Update ThorControls v${version.name}`;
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
if (ahead) {
  git('push', '-u', 'origin', 'main');
  ok('Pushed to main: GitHub is now building a test APK');
} else if (!release) {
  ok('GitHub already has everything. Nothing to deploy.');
  process.exit(0);
}

// ---------------------------------------------------------- 6. release
if (release) {
  step(`Publishing release v${version.name}`);
  const tag = `v${version.name}`;
  const localTag = gitTry('rev-parse', '--verify', '--quiet', `refs/tags/${tag}`).code === 0;
  const remoteTag = gitTry('ls-remote', '--tags', 'origin', `refs/tags/${tag}`).out !== '';
  if (localTag || remoteTag)
    fail(`${tag} was already released. Run "npm run bump" to raise the version, then "npm run release".`);
  git('tag', '-a', tag, '-m', `ThorControls ${tag}`);
  git('push', 'origin', tag);
  ok(`Tagged ${tag}: GitHub is building and publishing the release`);
  warn('A Release only appears if the 4 THOR_ signing secrets are set in the repo settings.');
  console.log(`\n  Releases: ${RELEASES_URL}`);
}

console.log(`\n  Watch the build: ${ACTIONS_URL}`);
console.log('  When it turns green: open the run, then Artifacts, then download the APK.\n');
