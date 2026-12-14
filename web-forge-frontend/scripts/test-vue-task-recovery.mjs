import assert from 'node:assert/strict'
import { webcrypto } from 'node:crypto'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { setImmediate } from 'node:timers/promises'
import { runInNewContext } from 'node:vm'
import { parse } from '@vue/compiler-sfc'
import ts from 'typescript'
import { computed, nextTick, ref } from 'vue'

// Execute the actual setup, substituting only imports, network, browser events and time.
const source = readFileSync(new URL('../src/pages/app/AppChatPage.vue', import.meta.url), 'utf8')
const { descriptor } = parse(source)
const { outputText } = ts.transpileModule(descriptor.scriptSetup.content, {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext },
  transformers: {
    before: [(context) => (file) => {
      const visit = (node) => ts.isMetaProperty(node)
        ? ts.factory.createIdentifier('testImportMeta')
        : ts.visitEachChild(node, visit, context)
      return ts.visitNode(ts.factory.updateSourceFile(file,
        file.statements.filter((statement) => !ts.isImportDeclaration(statement))), visit)
    }],
  },
})

const histories = (text = 'complete reply') => ({ data: { code: 0, data: {
  records: [
    { messageType: 'ai', message: text, createTime: '2026-01-01 00:00:02' },
    { messageType: 'user', message: 'generate a page', createTime: '2026-01-01 00:00:01' },
  ],
} } })
const progress = (status = 'READY') => ({ taskId: '13', status, latestReadyTaskId: '12' })

function createPage({ history = async () => histories(), task = async () => progress(), onPoll } = {}) {
  const sources = []
  const errors = []
  const submissions = []
  const retries = []
  let historyCalls = 0
  let statusCalls = 0
  let unmount
  class EventSourceStub {
    constructor(url) {
      this.url = url
      this.listeners = new Map()
      this.closeCalls = 0
      sources.push(this)
    }
    addEventListener(name, callback) { this.listeners.set(name, callback) }
    emit(name, data) { this.listeners.get(name)?.({ data: JSON.stringify(data) }) }
    close() { this.closeCalls++ }
  }
  class VisualEditorStub {
    clearSelection() {}
    setEnabled() {}
    detach() {}
  }
  const context = {
    ref, computed, nextTick, URLSearchParams, crypto: webcrypto,
    testImportMeta: { env: { VITE_VUE_TASK_ENABLED: 'true' } },
    onMounted() {}, onUnmounted(callback) { unmount = callback },
    useRoute: () => ({ params: { id: '1' } }), useRouter: () => ({ push() {} }),
    useLoginUserStore: () => ({ loginUser: { id: '9', userRole: 'user' } }),
    VisualEditor: VisualEditorStub, EventSource: EventSourceStub,
    CodeGenTypeEnum: { VUE_PROJECT: 'vue_project' },
    API_BASE_URL: '/api', request: { defaults: { baseURL: '/api' } },
    listAppChatHistory: async (...args) => { historyCalls++; return history(...args) },
    getVueTask: async (...args) => { statusCalls++; return task(...args) },
    getVueTaskEventsUrl: (id) => `/vue-tasks/${id}/events`,
    getVueTaskPreviewUrl: (id) => `/vue-tasks/${id}/preview/`,
    submitVueTask: async (...args) => { submissions.push(args); return '14' },
    retryVueTaskBuild: async (id) => { retries.push(id) },
    message: { error: (text) => errors.push(text), success() {}, info() {}, warning() {} },
    console: { error() {}, log() {} },
    setTimeout(callback, delay) {
      const timer = { cancelled: false }
      queueMicrotask(() => {
        if (timer.cancelled) return
        if (delay === 1500) onPoll?.(() => unmount())
        callback()
      })
      return timer
    },
    clearTimeout(timer) { if (timer) timer.cancelled = true },
  }
  runInNewContext(outputText.replace(/export\s*\{\s*\};?\s*$/, '') + `
    globalThis.page = { appId, appInfo, messages, isGenerating, isBuilding, followingVueTask,
      previewUrl, buildFailed, buildErrorMessage, generationFailure, failedTaskPrompt, currentVueTaskId,
      loadChatHistory, openVueTaskOutput, followVueTask, repairBuild, retryBuild };
  `, context)
  const page = context.page
  page.appId.value = '1'
  page.appInfo.value = { id: '1', userId: '9', codeGenType: 'vue_project' }
  return { page, sources, errors, submissions, retries,
    historyCalls: () => historyCalls, statusCalls: () => statusCalls }
}

test('snapshot replaces a partial draft, chunks append, and close flushes pending text once', async () => {
  const { page, sources } = createPage()
  const draft = { content: 'old draft', loading: true }
  const close = page.openVueTaskOutput('13', draft)
  sources[0].emit('snapshot', { text: 'A', truncated: true })
  sources[0].emit('chunk', { text: 'B', truncated: false })
  close()
  await nextTick()
  assert.equal(draft.content, '（较早的片段将在生成结束后从历史恢复）\n\nAB')
  assert.equal(draft.loading, false)
  close()
  assert.equal(sources[0].closeCalls, 1)
})

test('terminal task replaces its draft with durable history and the committed preview', async () => {
  const { page, sources, historyCalls } = createPage()
  const draft = { type: 'ai', content: 'partial draft', loading: true }
  page.messages.value = [draft]
  await page.followVueTask('13', draft, progress())
  assert.equal(page.messages.value.at(-1).content, 'complete reply')
  assert.equal(historyCalls(), 1)
  assert.equal(page.previewUrl.value, '/vue-tasks/12/preview/')
  assert.equal(sources[0].closeCalls, 1)
  assert.equal(page.followingVueTask.value, false)
})

test('temporary history transport failure retries before completing recovery', async () => {
  let calls = 0
  const { page, historyCalls, errors } = createPage({ history: async () => {
    if (++calls === 1) throw new Error('temporary history outage')
    return histories()
  } })
  page.messages.value = [{ type: 'ai', content: 'partial draft' }]
  await page.followVueTask('13', undefined, progress())
  assert.equal(historyCalls(), 2)
  assert.equal(page.messages.value.at(-1).content, 'complete reply')
  assert.deepEqual(errors, [])
})

test('history business failure is not mistaken for a successful restoration', async () => {
  let calls = 0
  const { page, historyCalls } = createPage({ history: async () => ++calls === 1
    ? { data: { code: 50000, message: 'temporary failure' } } : histories() })
  await page.followVueTask('13', undefined, progress())
  assert.equal(historyCalls(), 2)
  assert.equal(page.messages.value.at(-1).content, 'complete reply')
})

test('in-flight older history must finish before a fresh final history can restore the page', async () => {
  let resolveOlder
  let calls = 0
  const older = new Promise((resolve) => { resolveOlder = resolve })
  const { page, historyCalls } = createPage({ history: async () => ++calls === 1 ? older : histories() })
  const loading = page.loadChatHistory(true)
  const following = page.followVueTask('13', undefined, progress())
  resolveOlder(histories('older page'))
  await Promise.all([loading, following])
  assert.equal(historyCalls(), 2)
  assert.equal(page.messages.value.at(-1).content, 'complete reply')
})

test('persistent final history failure is bounded and explicitly asks the user to reopen', async () => {
  const { page, historyCalls, errors } = createPage({ history: async () => {
    throw new Error('history unavailable')
  } })
  await page.followVueTask('13', undefined, progress())
  assert.equal(historyCalls(), 5)
  assert.deepEqual(errors, ['恢复生成进度失败，请重新打开页面'])
  assert.equal(page.followingVueTask.value, false)
})

test('unmount closes output and stops further task polling', async () => {
  const { page, sources, statusCalls } = createPage({ onPoll: (unmount) => unmount() })
  await page.followVueTask('13', { content: '', loading: true }, progress('GENERATING'))
  assert.equal(sources[0].closeCalls, 1)
  assert.equal(statusCalls(), 0)
})

test('generation failure keeps the task reason and an unrecorded prompt visible', async () => {
  const { page } = createPage()
  await page.followVueTask('13', undefined, {
    ...progress('GEN_FAILED'), errorSummary: 'generation timed out', prompt: 'unrecorded request',
  })
  assert.equal(page.generationFailure.value, 'generation timed out')
  assert.equal(page.failedTaskPrompt.value, 'unrecorded request')
})

test('a successful retry clears the prompt warning when durable history now contains that prompt', async () => {
  let calls = 0
  const { page } = createPage({
    history: async () => {
      if (++calls === 1) throw new Error('temporary outage')
      return histories()
    },
    task: async () => ({ ...progress('GEN_FAILED'), prompt: 'generate a page' }),
  })
  page.messages.value = [{ type: 'user', content: 'older prompt' }]
  await page.followVueTask('13', undefined, { ...progress('GEN_FAILED'), prompt: 'generate a page' })
  assert.equal(page.failedTaskPrompt.value, '')
})

test('build failure keeps the previous preview, repair submits a new generation, retry reuses the task', async () => {
  const { page, submissions, retries } = createPage()
  await page.followVueTask('13', undefined, { ...progress('BUILD_FAILED'), errorSummary: 'syntax error' })
  assert.equal(page.buildFailed.value, true)
  assert.equal(page.previewUrl.value, '/vue-tasks/12/preview/')
  await page.repairBuild()
  await setImmediate()
  assert.equal(submissions.length, 1)
  assert.match(submissions[0][1], /syntax error/)
  assert.equal(submissions[0][3], '13', 'AI 修复必须以失败任务源码为起点')
  assert.equal(retries.length, 0)
  const retryPage = createPage()
  await retryPage.page.followVueTask('13', undefined, progress('BUILD_FAILED'))
  await retryPage.page.retryBuild()
  assert.deepEqual(retryPage.retries, ['13'])
  assert.equal(retryPage.submissions.length, 0)
  assert.equal(submissions.length, 1)
})

test('repair and retry do not submit for another owner or while a task is busy', async () => {
  for (const blocked of ['owner', 'following', 'building']) {
    const { page, submissions, retries } = createPage()
    page.currentVueTaskId.value = '13'
    page.buildFailed.value = true
    if (blocked === 'owner') page.appInfo.value.userId = 'someone-else'
    if (blocked === 'following') page.followingVueTask.value = true
    if (blocked === 'building') page.isBuilding.value = true
    await page.repairBuild()
    await page.retryBuild()
    assert.equal(submissions.length, 0, blocked)
    assert.equal(retries.length, 0, blocked)
  }
})

test('the actual task API sends the selected repair base and leaves ordinary submissions implicit', async () => {
  const client = readFileSync(new URL('../src/api/vueTaskController.ts', import.meta.url), 'utf8')
  const compiled = ts.transpileModule(client, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  }).outputText
  const sent = []
  const context = {
    exports: {},
    require(name) {
      if (name === '@/config/env') return { API_BASE_URL: '/api' }
      if (name === '@/request') return { __esModule: true, default: { post: async (url, body) => {
        sent.push({ url, body: JSON.parse(JSON.stringify(body)) })
        return { data: { code: 0, data: '14' } }
      } } }
      throw new Error(`Unexpected task API dependency: ${name}`)
    },
  }
  runInNewContext(compiled, context)
  await context.exports.submitVueTask('1', 'repair', 'request-1', '13')
  assert.deepEqual(sent[0], { url: '/vue-tasks', body: {
    appId: '1', prompt: 'repair', requestId: 'request-1', baseTaskId: '13',
  } })
  await context.exports.submitVueTask('1', 'new request', 'request-2')
  assert.deepEqual(sent[1].body, { appId: '1', prompt: 'new request', requestId: 'request-2' })
})
