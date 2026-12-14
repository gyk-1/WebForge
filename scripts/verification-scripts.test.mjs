import { test } from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, copyFileSync, writeFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve, sep } from 'node:path'
import { spawnSync, execFileSync } from 'node:child_process'

const unit = ['AiServiceToolLoopGuardTest', 'CompressingChatMemoryTest', 'VueTaskExecutionContextIntegrationTest',
  'VueTaskGenerationIntegrationTest', 'VueTaskStreamHandlerTest', 'VueProjectFilesTest',
  'VueTaskControllerTest', 'VueSharedArtifactsTest', 'ModelHttpClientConfigTest']
const external = ['VueGenerationTaskServiceIntegrationTest', 'VueGenerationCoordinatorIntegrationTest',
  'VueBuildCoordinatorIntegrationTest', 'VueTaskRedisEventsIntegrationTest', 'VueProjectBuilderProcessTest']

function fixture(script, work) {
  const root = mkdtempSync(join(tmpdir(), 'webforge-gate-test-'))
  try {
    mkdirSync(join(root, 'scripts'))
    copyFileSync(new URL(script, import.meta.url), join(root, 'scripts', script))
    return work(root, (...args) => spawnSync(process.execPath, [join(root, 'scripts', script), ...args],
      { cwd: root, encoding: 'utf8' }))
  } finally {
    assert.ok(resolve(root).startsWith(resolve(tmpdir()) + sep))
    rmSync(root, { recursive: true, force: true })
  }
}

function reports(root, names) {
  mkdirSync(join(root, 'target/surefire-reports'), { recursive: true })
  for (const name of names) report(root, name)
}
function report(root, name, counts = {}) {
  const { tests = 1, failures = 0, errors = 0, skipped = 0 } = counts
  writeFileSync(join(root, 'target/surefire-reports', 'TEST-' + name + '.xml'),
    '<testsuite name="fixture.' + name + '" tests="' + tests + '" failures="' + failures +
    '" errors="' + errors + '" skipped="' + skipped + '"></testsuite>')
}

test('report gate accepts executed suites and rejects missing, skipped, or failed coverage', () => {
  fixture('check-test-reports.mjs', (root, run) => {
    reports(root, unit)
    assert.equal(run().status, 0)
    report(root, unit[0], { failures: 1 })
    assert.notEqual(run().status, 0)
    report(root, unit[0], { skipped: 1 })
    assert.notEqual(run().status, 0)
    report(root, unit[0])
    rmSync(join(root, 'target/surefire-reports/TEST-' + unit[1] + '.xml'))
    assert.notEqual(run().status, 0)
    report(root, unit[1])
    rmSync(join(root, 'target/surefire-reports/TEST-ModelHttpClientConfigTest.xml'))
    assert.notEqual(run().status, 0, 'the real HTTP client contract suite must actually run')
  })
})

test('report gate only permits an explicitly omitted Broker suite', () => {
  fixture('check-test-reports.mjs', (root, run) => {
    reports(root, external)
    report(root, 'VueTaskMqIntegrationTest', { skipped: 1 })
    assert.equal(run('--require-external').status, 0)
    assert.notEqual(run('--require-external', '--with-rocketmq').status, 0)
    report(root, 'VueTaskMqIntegrationTest')
    assert.equal(run('--require-external', '--with-rocketmq').status, 0)
    report(root, external[0], { tests: 2, skipped: 1 })
    assert.notEqual(run('--require-external').status, 0)
  })
})

test('repository gate rejects credentials and forbidden configuration without printing values', () => {
  fixture('check-repository.mjs', (root, run) => {
    execFileSync('git', ['init', '--quiet', root], { stdio: 'ignore' })
    writeFileSync(join(root, 'safe.txt'), 'MODEL_API_KEY=${MODEL_API_KEY}\n')
    assert.equal(run().status, 0)
    const key = 'sk-' + 'a'.repeat(40)
    writeFileSync(join(root, 'unsafe.txt'), key)
    const rejected = run()
    assert.notEqual(rejected.status, 0)
    assert.ok(!rejected.stderr.includes(key))
    rmSync(join(root, 'unsafe.txt'))
    writeFileSync(join(root, 'application-local.yml'), 'spring: {}')
    assert.notEqual(run().status, 0)
  })
})
