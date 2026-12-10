#!/usr/bin/env node

import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';

const ROOT_DIR = process.cwd();

const JVM_MODULES = new Set(['bili-api', 'bili-subtitle']);
const ANDROID_MODULES = new Set([
  'app',
  'core',
  'data',
  'danmaku',
  'danmaku-engine',
  'player',
]);
const PROTO_MODULES = new Set(['bili-api-grpc']);
const ALL_MODULES = new Set([...JVM_MODULES, ...ANDROID_MODULES, ...PROTO_MODULES]);

const REVERSE_DEPS = {
  'bili-api-grpc': ['bili-api'],
  'bili-api': ['data', 'danmaku', 'player', 'app'],
  'bili-subtitle': ['app'],
  core: ['player', 'app'],
  'danmaku-engine': ['danmaku', 'app'],
  danmaku: ['app'],
  data: ['app'],
  player: ['app'],
  app: [],
};

const GENERIC_SYMBOLS = new Set([
  'State',
  'Action',
  'Event',
  'Item',
  'Data',
  'Type',
  'Mode',
  'Info',
  'Config',
  'Result',
  'Error',
  'Utils',
  'Util',
  'Helper',
  'Model',
  'UiState',
  'UiEffect',
  'Companion',
]);

const MAX_TARGETED_TESTS_PER_MODULE = 25;

function parseArgs(argv) {
  const options = {
    base: null,
    includeAndroidTestCompile: false,
    dryRun: false,
    all: false,
    gradleArgs: [],
  };

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--include-android-test-compile') {
      options.includeAndroidTestCompile = true;
    } else if (arg === '--dry-run') {
      options.dryRun = true;
    } else if (arg === '--all') {
      options.all = true;
    } else if (arg === '--base') {
      if (i + 1 >= argv.length) {
        throw new Error('--base requires a git ref argument');
      }
      options.base = argv[++i];
    } else if (arg.startsWith('--base=')) {
      options.base = arg.slice('--base='.length);
    } else if (arg === '--gradle-arg') {
      if (i + 1 >= argv.length) {
        throw new Error('--gradle-arg requires an argument');
      }
      options.gradleArgs.push(argv[++i]);
    } else if (arg.startsWith('--gradle-arg=')) {
      options.gradleArgs.push(arg.slice('--gradle-arg='.length));
    } else if (arg === '-h' || arg === '--help') {
      printUsage();
      process.exit(0);
    } else {
      throw new Error(`Unknown argument: ${arg}`);
    }
  }
  return options;
}

function printUsage() {
  console.log(`Usage: node scripts/run_changed_tests.mjs [options]

Options:
  --base <ref>                    Compare <ref>..HEAD (CI mode). Omit for local uncommitted + untracked changes.
  --include-android-test-compile  Also run :<module>:compileDebugAndroidTestKotlin for changed Android modules.
  --dry-run                       Print changed files and resolved Gradle command without running it.
  --all                           Force running full test suite.
  --gradle-arg <arg>              Extra argument forwarded to Gradle (repeatable, e.g. --offline, --stacktrace).
  -h, --help                      Show this help message.`);
}

function runGit(args, allowFailure = false) {
  try {
    return execFileSync('git', args, {
      cwd: ROOT_DIR,
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
    }).trim();
  } catch (err) {
    if (allowFailure) return null;
    throw err;
  }
}

function getChangedFiles(baseRef) {
  if (baseRef !== null) {
    let resolvedBase = baseRef.trim();
    if (!resolvedBase || /^0+$/.test(resolvedBase) || runGit(['rev-parse', '--verify', resolvedBase], true) === null) {
      if (runGit(['rev-parse', '--verify', 'HEAD~1'], true) !== null) {
        resolvedBase = 'HEAD~1';
      } else {
        return { forceAll: true, files: [] };
      }
    }
    const output = runGit(['diff', '--name-only', `${resolvedBase}..HEAD`], false);
    const files = output ? output.split(/\r?\n/).filter(Boolean) : [];
    return { forceAll: false, files };
  }

  // Local mode: tracked changes vs HEAD + untracked non-ignored files
  const hasHead = runGit(['rev-parse', '--verify', 'HEAD'], true) !== null;
  const trackedRaw = hasHead
    ? runGit(['diff', '--name-only', 'HEAD'], false)
    : runGit(['ls-files'], false);
  const untrackedRaw = runGit(['ls-files', '--others', '--exclude-standard'], false);

  const fileSet = new Set();
  for (const line of `${trackedRaw || ''}\n${untrackedRaw || ''}`.split(/\r?\n/)) {
    const trimmed = line.trim().replace(/\\/g, '/');
    if (trimmed) fileSet.add(trimmed);
  }
  return { forceAll: false, files: [...fileSet].sort() };
}

function isIgnoredNonCodePath(relPath) {
  if (relPath === 'CHANGELOG.md') return false;
  if (
    relPath.startsWith('docs/') ||
    relPath.startsWith('bv/') ||
    relPath.startsWith('.github/') ||
    relPath.startsWith('scripts/') ||
    relPath.startsWith('gradle/wrapper/') ||
    relPath.includes('/.kotlin/') ||
    relPath.startsWith('.kotlin/') ||
    relPath.endsWith('.md') ||
    relPath === '.gitignore' ||
    relPath === '.editorconfig' ||
    relPath === 'local.properties.template' ||
    relPath === 'signing.properties.template' ||
    relPath.startsWith('LICENSE')
  ) {
    return true;
  }
  return false;
}

function isGlobalBuildFile(relPath) {
  return (
    relPath === 'build.gradle.kts' ||
    relPath === 'settings.gradle.kts' ||
    relPath === 'gradle.properties' ||
    relPath === 'gradle/libs.versions.toml' ||
    relPath.startsWith('buildSrc/') ||
    relPath.startsWith('config/')
  );
}

function testTaskForModule(moduleName) {
  if (JVM_MODULES.has(moduleName)) return `:${moduleName}:test`;
  if (ANDROID_MODULES.has(moduleName)) return `:${moduleName}:testDebugUnitTest`;
  return null;
}

function compileTestTaskForModule(moduleName) {
  if (JVM_MODULES.has(moduleName)) return `:${moduleName}:testClasses`;
  if (ANDROID_MODULES.has(moduleName)) return `:${moduleName}:compileDebugUnitTestKotlin`;
  return null;
}

function hasAndroidTestDir(moduleName) {
  return (
    ANDROID_MODULES.has(moduleName) &&
    fs.existsSync(path.join(ROOT_DIR, moduleName, 'src', 'androidTest'))
  );
}

function collectTestFiles(moduleName) {
  const testRoot = path.join(ROOT_DIR, moduleName, 'src', 'test');
  if (!fs.existsSync(testRoot)) return [];

  const results = [];
  const stack = [testRoot];
  while (stack.length > 0) {
    const dir = stack.pop();
    const entries = fs.readdirSync(dir, { withFileTypes: true });
    for (const entry of entries) {
      const fullPath = path.join(dir, entry.name);
      if (entry.isDirectory()) {
        stack.push(fullPath);
      } else if (entry.isFile() && (entry.name.endsWith('.kt') || entry.name.endsWith('.java'))) {
        results.push(fullPath);
      }
    }
  }
  return results;
}

const testIndexCache = new Map();

function getModuleTestIndex(moduleName) {
  if (testIndexCache.has(moduleName)) return testIndexCache.get(moduleName);

  const testFiles = collectTestFiles(moduleName);
  const entries = [];
  for (const fullPath of testFiles) {
    const content = fs.readFileSync(fullPath, 'utf8');
    const isTestClass = /@(Test|ParameterizedTest|RepeatedTest)\b/.test(content);
    const pkgMatch = content.match(/^\s*package\s+([A-Za-z0-9_.]+)/m);
    const pkg = pkgMatch ? pkgMatch[1] : '';
    const stem = path.basename(fullPath, path.extname(fullPath));
    // Prefer top-level class matching file stem or first top-level class declaration
    const classMatches = [...content.matchAll(/^\s*(?:public\s+|internal\s+|open\s+|abstract\s+|sealed\s+)*class\s+([A-Za-z0-9_]+)/gm)].map(
      (m) => m[1],
    );
    const className = classMatches.includes(stem) ? stem : classMatches[0] || stem;
    const fqn = pkg ? `${pkg}.${className}` : className;

    entries.push({
      relPath: path.relative(ROOT_DIR, fullPath).replace(/\\/g, '/'),
      stem,
      fqn,
      isTestClass,
      content,
    });
  }

  testIndexCache.set(moduleName, entries);
  return entries;
}

function extractMainFileMetadata(absPath, relPath) {
  const stem = path.basename(relPath, path.extname(relPath));
  const symbols = new Set();
  if (stem.length >= 4 && !GENERIC_SYMBOLS.has(stem)) {
    symbols.add(stem);
  }
  if (stem.endsWith('Kt') && stem.length > 4) {
    symbols.add(stem.slice(0, -2));
  }

  let pkg = '';
  if (fs.existsSync(absPath)) {
    const content = fs.readFileSync(absPath, 'utf8');
    const pkgMatch = content.match(/^\s*package\s+([A-Za-z0-9_.]+)/m);
    if (pkgMatch) pkg = pkgMatch[1];

    const declRegex =
      /^(?:public|internal|private|open|abstract|sealed|data|value|enum|annotation|\s)*\b(?:class|interface|object)\s+([A-Z][A-Za-z0-9_]*)/gm;
    for (const match of content.matchAll(declRegex)) {
      const name = match[1];
      if (name.length >= 4 && !GENERIC_SYMBOLS.has(name)) {
        symbols.add(name);
      }
    }
  }

  return { stem, pkg, symbols: [...symbols] };
}

function escapeRegExp(str) {
  return str.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function matchesWord(content, symbol) {
  return new RegExp(`\\b${escapeRegExp(symbol)}\\b`).test(content);
}

function resolveChangedTests(changedFiles) {
  const fullModuleTests = new Set();
  const targetedTestsByModule = new Map(); // module -> Set<fqn>
  const compileCheckModules = new Set();
  const touchedAndroidModules = new Set();
  let hasGlobalBuildChange = false;
  let hasAnyModuleChange = false;

  const addTargetedTest = (moduleName, fqn) => {
    if (!targetedTestsByModule.has(moduleName)) {
      targetedTestsByModule.set(moduleName, new Set());
    }
    targetedTestsByModule.get(moduleName).add(fqn);
  };

  for (const relPath of changedFiles) {
    if (isIgnoredNonCodePath(relPath)) continue;

    if (relPath === 'CHANGELOG.md') {
      hasAnyModuleChange = true;
      addTargetedTest('app', 'dev.frost819.newbv.app.util.ReleaseNotesParserTest');
      continue;
    }

    if (isGlobalBuildFile(relPath)) {
      hasGlobalBuildChange = true;
      continue;
    }

    const parts = relPath.split('/');
    const moduleName = parts[0];
    if (!ALL_MODULES.has(moduleName)) {
      continue;
    }

    hasAnyModuleChange = true;
    if (ANDROID_MODULES.has(moduleName)) {
      touchedAndroidModules.add(moduleName);
    }

    // Proto module maps directly to :bili-api tests
    if (PROTO_MODULES.has(moduleName)) {
      fullModuleTests.add('bili-api');
      continue;
    }

    // Module build.gradle.kts / resources / AndroidManifest -> run that module's full unit tests
    if (
      relPath === `${moduleName}/build.gradle.kts` ||
      relPath.startsWith(`${moduleName}/src/main/res/`) ||
      relPath === `${moduleName}/src/main/AndroidManifest.xml` ||
      relPath.startsWith(`${moduleName}/schemas/`)
    ) {
      fullModuleTests.add(moduleName);
      continue;
    }

    // androidTest changes -> compile check for that module
    if (relPath.startsWith(`${moduleName}/src/androidTest/`)) {
      if (ANDROID_MODULES.has(moduleName)) {
        touchedAndroidModules.add(moduleName);
      }
      continue;
    }

    // integrationTest changes in bili-api -> compile check
    if (relPath.startsWith(`${moduleName}/src/integrationTest/`)) {
      compileCheckModules.add(moduleName);
      continue;
    }

    // Unit test file changes
    if (relPath.startsWith(`${moduleName}/src/test/`)) {
      const absPath = path.join(ROOT_DIR, relPath);
      if (!fs.existsSync(absPath)) {
        // Deleted test file: verify test compilation for the module
        compileCheckModules.add(moduleName);
        continue;
      }

      if (relPath.endsWith('.kt') || relPath.endsWith('.java')) {
        const index = getModuleTestIndex(moduleName);
        const entry = index.find((item) => item.relPath === relPath);
        if (entry && entry.isTestClass) {
          addTargetedTest(moduleName, entry.fqn);
        } else {
          // Test helper / non-@Test file: find tests in the same module referencing its symbols
          const meta = extractMainFileMetadata(absPath, relPath);
          let matched = 0;
          for (const testEntry of index) {
            if (!testEntry.isTestClass) continue;
            if (meta.symbols.some((sym) => matchesWord(testEntry.content, sym))) {
              addTargetedTest(moduleName, testEntry.fqn);
              matched++;
            }
          }
          if (matched === 0) compileCheckModules.add(moduleName);
        }
      } else {
        // Test resource changed
        fullModuleTests.add(moduleName);
      }
      continue;
    }

    // Main source file changes
    if (relPath.startsWith(`${moduleName}/src/main/`)) {
      const absPath = path.join(ROOT_DIR, relPath);
      if (!relPath.endsWith('.kt') && !relPath.endsWith('.java')) {
        fullModuleTests.add(moduleName);
        continue;
      }

      const meta = extractMainFileMetadata(absPath, relPath);
      let matchedAny = false;

      // 1. Same module tests
      const ownIndex = getModuleTestIndex(moduleName);
      for (const testEntry of ownIndex) {
        if (!testEntry.isTestClass) continue;
        const filenameMatch =
          meta.stem.length >= 4 &&
          testEntry.stem.toLowerCase().includes(meta.stem.toLowerCase());
        const symbolMatch = meta.symbols.some((sym) => matchesWord(testEntry.content, sym));
        if (filenameMatch || symbolMatch) {
          addTargetedTest(moduleName, testEntry.fqn);
          matchedAny = true;
        }
      }

      // 2. Direct reverse-dependent modules
      const downstreamModules = REVERSE_DEPS[moduleName] || [];
      for (const downMod of downstreamModules) {
        const downIndex = getModuleTestIndex(downMod);
        for (const testEntry of downIndex) {
          if (!testEntry.isTestClass) continue;
          const hasPackageRef = !meta.pkg || testEntry.content.includes(meta.pkg);
          const symbolMatch = meta.symbols.some((sym) => matchesWord(testEntry.content, sym));
          if (hasPackageRef && symbolMatch) {
            addTargetedTest(downMod, testEntry.fqn);
            matchedAny = true;
          }
        }
      }

      if (!matchedAny) {
        compileCheckModules.add(moduleName);
      }
    }
  }

  const onlyGlobalBuildChanged = hasGlobalBuildChange && !hasAnyModuleChange;

  return {
    onlyGlobalBuildChanged,
    fullModuleTests,
    targetedTestsByModule,
    compileCheckModules,
    touchedAndroidModules,
  };
}

function buildGradleTasks(resolution, options, forceAllFromGit) {
  const args = [];

  if (options.all || forceAllFromGit || resolution.onlyGlobalBuildChanged) {
    args.push('test');
    if (options.includeAndroidTestCompile) {
      args.push('compileDebugAndroidTestKotlin');
    }
    args.push(...options.gradleArgs);
    return args;
  }

  const orderedModules = [...JVM_MODULES, ...ANDROID_MODULES];
  const scheduledTestModules = new Set();

  for (const mod of orderedModules) {
    const task = testTaskForModule(mod);
    if (!task) continue;

    if (resolution.fullModuleTests.has(mod)) {
      args.push(task);
      scheduledTestModules.add(mod);
      continue;
    }

    const targets = resolution.targetedTestsByModule.get(mod);
    if (targets && targets.size > 0) {
      scheduledTestModules.add(mod);
      if (targets.size > MAX_TARGETED_TESTS_PER_MODULE) {
        args.push(task);
      } else {
        args.push(task);
        for (const fqn of [...targets].sort()) {
          args.push('--tests', fqn);
        }
      }
    }
  }

  for (const mod of [...resolution.compileCheckModules].sort()) {
    if (scheduledTestModules.has(mod)) continue;
    const compileTask = compileTestTaskForModule(mod);
    if (compileTask) args.push(compileTask);
  }

  if (options.includeAndroidTestCompile) {
    for (const mod of [...resolution.touchedAndroidModules].sort()) {
      if (hasAndroidTestDir(mod)) {
        args.push(`:${mod}:compileDebugAndroidTestKotlin`);
      }
    }
  }

  if (args.length > 0) {
    args.push(...options.gradleArgs);
  }
  return args;
}

function main() {
  const options = parseArgs(process.argv.slice(2));
  const { forceAll, files } = getChangedFiles(options.base);
  const resolution = resolveChangedTests(files);
  const gradleArgs = buildGradleTasks(resolution, options, forceAll);

  console.log('=== Changed files ===');
  if (files.length === 0) {
    console.log('(none)');
  } else {
    for (const f of files) {
      console.log(`  - ${f}`);
    }
  }

  if (gradleArgs.length === 0) {
    console.log('\nNo code or testable resources changed. Skipping Gradle test execution.');
    process.exit(0);
  }

  const displayCmd =
    process.platform === 'win32'
      ? `gradlew.bat ${gradleArgs.join(' ')}`
      : `./gradlew ${gradleArgs.join(' ')}`;

  console.log('\n=== Resolved Gradle command ===');
  console.log(displayCmd);

  if (options.dryRun) {
    process.exit(0);
  }

  const result =
    process.platform === 'win32'
      ? spawnSync('cmd.exe', ['/c', 'gradlew.bat', ...gradleArgs], {
          cwd: ROOT_DIR,
          stdio: 'inherit',
        })
      : spawnSync('./gradlew', gradleArgs, {
          cwd: ROOT_DIR,
          stdio: 'inherit',
        });

  if (result.error) {
    console.error(`Failed to run Gradle: ${result.error.message}`);
    process.exit(1);
  }
  process.exit(result.status ?? 1);
}

main();
