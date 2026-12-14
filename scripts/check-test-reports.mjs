import { readdirSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const args = process.argv.slice(2)
let reportsDirectory
const reportIndex = args.indexOf('--reports-dir')
if (reportIndex >= 0) {
  reportsDirectory = args[reportIndex + 1]
  if (!reportsDirectory || reportsDirectory.startsWith('--')) throw new Error('Missing --reports-dir value')
  args.splice(reportIndex, 2)
}
if (args.some(arg => arg !== '--require-external' && arg !== '--with-rocketmq')) throw new Error('Unknown report option')
const external = args.includes('--require-external')
const broker = args.includes('--with-rocketmq')
if (broker && !external) throw new Error('--with-rocketmq requires --require-external')
const directory = reportsDirectory ? resolve(reportsDirectory) : resolve(fileURLToPath(new URL('../target/surefire-reports', import.meta.url)))
const suites = new Map()
for (const file of readdirSync(directory).filter(name => /^TEST-.*\.xml$/.test(name))) {
  const xml = readFileSync(resolve(directory, file), 'utf8')
  const header = xml.match(/<testsuite\s+([^>]+)>/)?.[1]
  if (!header) throw new Error('Malformed report: ' + file)
  const attrs = Object.fromEntries([...header.matchAll(/([\w.-]+)="([^"]*)"/g)].map(match => [match[1], match[2]]))
  const result = Object.fromEntries(['tests', 'failures', 'errors', 'skipped'].map(key => [key, Number(attrs[key] ?? 0)]))
  if (Object.values(result).some(value => !Number.isFinite(value))) throw new Error('Invalid counts in ' + file)
  if (result.failures || result.errors) throw new Error('Failed suite: ' + attrs.name)
  suites.set(attrs.name.split('.').at(-1), result)
}
const required = external
  ? ['VueGenerationTaskServiceIntegrationTest', 'VueGenerationCoordinatorIntegrationTest',
    'VueBuildCoordinatorIntegrationTest', 'VueTaskRedisEventsIntegrationTest', 'VueProjectBuilderProcessTest']
  : ['AiServiceToolLoopGuardTest', 'CompressingChatMemoryTest', 'VueTaskExecutionContextIntegrationTest',
    'VueTaskGenerationIntegrationTest', 'VueTaskStreamHandlerTest', 'VueProjectFilesTest',
    'VueTaskControllerTest', 'VueSharedArtifactsTest', 'ModelHttpClientConfigTest']
if (broker) required.push('VueTaskMqIntegrationTest')
for (const name of required) {
  const result = suites.get(name)
  if (!result || result.tests <= 0 || result.tests === result.skipped) throw new Error('Required suite did not run: ' + name)
}
for (const [name, result] of suites) {
  const allowedSkip = external && !broker && name === 'VueTaskMqIntegrationTest'
  if (result.skipped && !allowedSkip) throw new Error('Unexpected skip: ' + name + ' (' + result.skipped + ')')
  if (allowedSkip && result.skipped) console.log('Explicitly omitted Broker suite: ' + name)
}
const total = [...suites.values()].reduce((sum, suite) => sum + suite.tests - suite.skipped, 0)
console.log('Verified ' + total + ' executed tests in ' + suites.size + ' suites; required coverage present.')
