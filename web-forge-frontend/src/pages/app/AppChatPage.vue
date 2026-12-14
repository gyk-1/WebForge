<template>
  <div id="appChatPage">
    <!-- 顶部栏 -->
    <div class="header-bar">
      <div class="header-left">
        <h1 class="app-name">{{ appInfo?.appName || '网站生成器' }}</h1>
        <a-tag v-if="appInfo?.codeGenType" color="blue" class="code-gen-type-tag">
          {{ formatCodeGenType(appInfo.codeGenType) }}
        </a-tag>
      </div>
      <div class="header-right">
        <a-button type="default" @click="showAppDetail">
          <template #icon>
            <InfoCircleOutlined />
          </template>
          应用详情
        </a-button>
        <a-button
          type="primary"
          ghost
          @click="downloadCode"
          :loading="downloading"
          :disabled="!isOwner || usesVueTasks"
        >
          <template #icon>
            <DownloadOutlined />
          </template>
          下载代码
        </a-button>
        <a-button type="primary" @click="deployApp" :loading="deploying" :disabled="usesVueTasks">
          <template #icon>
            <CloudUploadOutlined />
          </template>
          部署按钮
        </a-button>
      </div>
    </div>

    <!-- 主要内容区域 -->
    <div class="main-content">
      <!-- 左侧对话区域 -->
      <div class="chat-section">
        <!-- 消息区域 -->
        <div class="messages-container" ref="messagesContainer">
          <!-- 加载更多按钮 -->
          <div v-if="hasMoreHistory" class="load-more-container">
            <a-button type="link" @click="loadMoreHistory" :loading="loadingHistory" size="small">
              加载更多历史消息
            </a-button>
          </div>
          <div v-for="(message, index) in messages" :key="index" class="message-item">
            <div v-if="message.type === 'user'" class="user-message">
              <div class="message-content">{{ message.content }}</div>
              <div class="message-avatar">
                <a-avatar :src="loginUserStore.loginUser.userAvatar" />
              </div>
            </div>
            <div v-else class="ai-message">
              <div class="message-avatar">
                <a-avatar :src="aiAvatar" />
              </div>
              <div class="message-content">
                <MarkdownRenderer v-if="message.content" :content="message.content" />
                <div v-if="message.loading" class="loading-indicator">
                  <a-spin size="small" />
                  <span>AI 正在思考...</span>
                </div>
              </div>
            </div>
          </div>
        </div>

        <a-alert v-if="generationFailure" type="warning" show-icon class="generation-failure"
          :message="generationFailure" :description="failedTaskPrompt" />

        <!-- 可视化选中元素卡片 -->
        <div v-if="selectedElement" class="selected-element-card">
          <div class="selected-element-info">
            <a-tag color="blue">{{ selectedElement.tagName }}</a-tag>
            <span class="selected-element-text">{{ selectedElement.textContent || '（无文本内容）' }}</span>
            <span class="selected-element-selector">{{ selectedElement.selector }}</span>
          </div>
          <a-button type="link" size="small" @click="clearSelectedElement">取消选中</a-button>
        </div>
        <!-- 用户消息输入框 -->
        <div class="input-container">
          <div class="input-wrapper">
            <a-tooltip v-if="!isOwner" title="无法在别人的作品下对话哦~" placement="top">
              <a-textarea
                v-model:value="userInput"
                placeholder="请描述你想生成的网站，越详细效果越好哦"
                :rows="4"
                :maxlength="1000"
                @keydown.enter.prevent="sendMessage"
                :disabled="isGenerating || !isOwner"
              />
            </a-tooltip>
            <a-textarea
              v-else
              v-model:value="userInput"
              placeholder="请描述你想生成的网站，越详细效果越好哦"
              :rows="4"
              :maxlength="1000"
              @keydown.enter.prevent="sendMessage"
            :disabled="chatBusy"
            />
            <div class="input-actions">
              <a-button
                type="primary"
                @click="sendMessage"
                :loading="isGenerating"
                :disabled="!isOwner || chatBusy"
              >
                <template #icon>
                  <SendOutlined />
                </template>
              </a-button>
            </div>
          </div>
        </div>
      </div>
      <!-- 右侧网页展示区域 -->
      <div class="preview-section">
        <div class="preview-header">
          <h3>生成后的网页展示</h3>
          <div class="preview-actions">
            <a-button
              v-if="previewUrl && !buildFailed && !usesVueTasks"
              :type="editMode ? 'primary' : 'link'"
              :disabled="!isOwner || isGenerating || isBuilding"
              @click="toggleEditMode"
            >
              <template #icon>
                <AimOutlined v-if="!editMode" />
                <CloseCircleOutlined v-else />
              </template>
              {{ editMode ? '退出编辑' : '可视化编辑' }}
            </a-button>
            <a-button v-if="previewUrl" type="link" @click="openInNewTab">
              <template #icon>
                <ExportOutlined />
              </template>
              新窗口打开
            </a-button>
          </div>
        </div>
        <div class="preview-content" :class="{ 'task-preview': usesVueTasks && previewUrl }">
          <div v-if="buildFailed" class="preview-error">
            <p class="preview-error-title">
              {{ usesVueTasks && previewUrl ? '本次构建失败，正在显示上一版' : '产物构建失败，暂时无法预览' }}
            </p>
            <pre class="preview-error-detail">{{ buildErrorMessage }}</pre>
            <a-space v-if="isOwner" wrap>
              <a-button type="primary" :disabled="chatBusy || isBuilding" @click="repairBuild">
                让 AI 修复并构建
              </a-button>
              <a-button :loading="isBuilding" :disabled="chatBusy" @click="retryBuild">
                仅重试构建
              </a-button>
            </a-space>
          </div>
          <div v-else-if="!previewUrl && !isGenerating && !isBuilding" class="preview-placeholder">
            <div class="placeholder-icon">🌐</div>
            <p>{{ generationFailure ? '本次生成未完成，暂无可预览版本' : '网站文件生成完成后将在这里展示' }}</p>
          </div>
          <div
            v-else-if="isGenerating || isBuilding"
            class="preview-loading"
            :class="{ 'is-building': isBuilding && !isGenerating }"
          >
            <a-spin size="large" />
            <p>
              {{ isGenerating ? '正在生成网站...' : '正在构建产物（npm install + vite build）...' }}
            </p>
          </div>
          <iframe
            v-if="previewUrl && (usesVueTasks || (!buildFailed && !isGenerating && !isBuilding))"
            ref="previewIframe"
            :src="previewUrl"
            class="preview-iframe"
            frameborder="0"
            @load="onIframeLoad"
          ></iframe>
        </div>
      </div>
    </div>

    <!-- 应用详情弹窗 -->
    <AppDetailModal
      v-model:open="appDetailVisible"
      :app="appInfo"
      :show-actions="isOwner || isAdmin"
      @edit="editApp"
      @delete="deleteApp"
    />

    <!-- 部署成功弹窗 -->
    <DeploySuccessModal
      v-model:open="deployModalVisible"
      :deploy-url="deployUrl"
      @open-site="openDeployedSite"
    />
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, nextTick, onUnmounted, computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { message } from 'ant-design-vue'
import { useLoginUserStore } from '@/stores/loginUser'
import {
  getAppVoById,
  getAppBuildStatus,
  retryBuildApp,
  deployApp as deployAppApi,
  deleteApp as deleteAppApi,
} from '@/api/appController'
import { listAppChatHistory } from '@/api/chatHistoryController.ts'
import {
  getLatestVueTask,
  getVueTask,
  getVueTaskEventsUrl,
  getVueTaskPreviewUrl,
  retryVueTaskBuild,
  submitVueTask,
  type VueTaskProgress,
} from '@/api/vueTaskController'
import { CodeGenTypeEnum, formatCodeGenType } from '@/utils/codeGenTypes'
import request from '@/request'

import MarkdownRenderer from '@/components/MarkdownRenderer.vue'
import AppDetailModal from '@/components/AppDetailModal.vue'
import DeploySuccessModal from '@/components/DeploySuccessModal.vue'
import aiAvatar from '@/assets/aiAvatar.png'
import { API_BASE_URL, getStaticPreviewUrl } from '@/config/env'

import {
  CloudUploadOutlined,
  SendOutlined,
  ExportOutlined,
  InfoCircleOutlined,
  AimOutlined,
  CloseCircleOutlined,
} from '@ant-design/icons-vue'
import { VisualEditor, formatSelectedElement, type SelectedElementInfo } from '@/utils/visualEditor'

const route = useRoute()
const router = useRouter()
const loginUserStore = useLoginUserStore()

// 应用信息
const appInfo = ref<API.AppVO>()
const appId = ref<string>('')

// 对话相关
interface Message {
  type: 'user' | 'ai'
  content: string
  loading?: boolean
  createTime?: string
}

const messages = ref<Message[]>([])
const userInput = ref('')
const isGenerating = ref(false)
const messagesContainer = ref<HTMLElement>()

// 对话历史相关
const loadingHistory = ref(false)
const hasMoreHistory = ref(false)
const lastCreateTime = ref<string>()
const historyLoaded = ref(false)

// 预览相关
const previewUrl = ref('')
const previewReady = ref(false)

// 可视化编辑相关
const previewIframe = ref<HTMLIFrameElement>()
const editMode = ref(false)
const selectedElement = ref<SelectedElementInfo | null>(null)
const visualEditor = new VisualEditor()
visualEditor.onSelectionChange = (info) => {
  selectedElement.value = info
}

const toggleEditMode = () => {
  editMode.value = !editMode.value
  visualEditor.setEnabled(editMode.value)
}

const clearSelectedElement = () => {
  visualEditor.clearSelection()
}

// 构建状态：Vue 产物的 dist 是流结束后异步 npm 构建出来的，
// 立刻设预览地址必然 404，而 iframe 的 src 之后不再变化，白屏无法自愈（复盘 02 §3.2）
const isBuilding = ref(false)
const buildFailed = ref(false)
const buildErrorMessage = ref('')
const generationFailure = ref('')
const failedTaskPrompt = ref('')
const restoringVueTask = ref(false)
const followingVueTask = ref(false)
const currentVueTaskId = ref<string>()
let stopVueTaskOutput: (() => void) | undefined
let pageActive = true
// 每次进入等待都换一个新的令牌，卸载或重新生成时让上一轮轮询自己退出
let buildWaitToken = 0
const BUILD_POLL_INTERVAL = 1500
// 冷缓存时 npm install 可达数分钟，这里给 200 × 1.5s = 5 分钟
const BUILD_POLL_MAX_TIMES = 200

// 部署相关
const deploying = ref(false)
const deployModalVisible = ref(false)
const deployUrl = ref('')

// 权限相关
const isOwner = computed(() => {
  return appInfo.value?.userId === loginUserStore.loginUser.id
})

// 试点页面通过环境变量显式启用 Vue 后台任务。
const usesVueTasks = computed(() => import.meta.env.VITE_VUE_TASK_ENABLED === 'true'
  && isOwner.value && appInfo.value?.codeGenType === CodeGenTypeEnum.VUE_PROJECT)
const chatBusy = computed(() => isGenerating.value
  || (usesVueTasks.value && (restoringVueTask.value || followingVueTask.value || isBuilding.value)))

const isAdmin = computed(() => {
  return loginUserStore.loginUser.userRole === 'admin'
})

// 应用详情相关
const appDetailVisible = ref(false)

// 显示应用详情
const showAppDetail = () => {
  appDetailVisible.value = true
}

// 加载对话历史
const loadChatHistory = async (isLoadMore = false, quiet = false): Promise<boolean> => {
  if (!appId.value || loadingHistory.value) return false
  loadingHistory.value = true
  try {
    const params: API.listAppChatHistoryParams = {
      appId: appId.value,
      pageSize: 10,
    }
    // 如果是加载更多，传递最后一条消息的创建时间作为游标
    if (isLoadMore && lastCreateTime.value) {
      params.lastCreateTime = lastCreateTime.value
    }
    const res = await listAppChatHistory(params)
    if (res.data.code === 0 && res.data.data) {
      const chatHistories = res.data.data.records || []
      if (chatHistories.length > 0) {
        // 将对话历史转换为消息格式，并按时间正序排列（老消息在前）
        const historyMessages: Message[] = chatHistories
          .map((chat) => ({
            type: (chat.messageType === 'user' ? 'user' : 'ai') as 'user' | 'ai',
            content: chat.message || '',
            createTime: chat.createTime,
          }))
          .reverse() // 反转数组，让老消息在前
        if (isLoadMore) {
          // 加载更多时，将历史消息添加到开头
          messages.value.unshift(...historyMessages)
        } else {
          // 初始加载，直接设置消息列表
          messages.value = historyMessages
        }
        // 更新游标
        lastCreateTime.value = chatHistories[chatHistories.length - 1]?.createTime
        // 检查是否还有更多历史
        hasMoreHistory.value = chatHistories.length === 10
      } else {
        hasMoreHistory.value = false
      }
      historyLoaded.value = true
      return true
    }
  } catch (error) {
    console.error('加载对话历史失败：', error)
    if (!quiet) message.error('加载对话历史失败')
  } finally {
    loadingHistory.value = false
  }
  return false
}

// 加载更多历史消息
const loadMoreHistory = async () => {
  await loadChatHistory(true)
}

// 获取应用信息
const fetchAppInfo = async () => {
  const id = route.params.id as string
  if (!id) {
    message.error('应用ID不存在')
    router.push('/')
    return
  }

  appId.value = id

  try {
    const res = await getAppVoById({ id: id as unknown as number })
    if (res.data.code === 0 && res.data.data) {
      appInfo.value = res.data.data
      restoringVueTask.value = usesVueTasks.value

      // 先加载对话历史
      await loadChatHistory()
      if (!pageActive) return
      if (usesVueTasks.value) {
        const task = await getLatestVueTask(id)
        if (!pageActive) return
        if (task) {
          let draft: Message | undefined
          if (task.status === 'QUEUED' || task.status === 'GENERATING') {
            messages.value.push({ type: 'user', content: task.prompt ?? '' })
            messages.value.push({ type: 'ai', content: '', loading: true })
            draft = messages.value.at(-1)
          }
          void followVueTask(task.taskId, draft, task)
          return
        }
      }
      // 预览地址由调用方通过 waitForBuild 决定：这里只管数据和历史
      // 检查是否需要自动发送初始提示词
      // 只有在是自己的应用且没有对话历史时才自动发送
      if (
        appInfo.value.initPrompt &&
        isOwner.value &&
        messages.value.length === 0 &&
        historyLoaded.value
      ) {
        await sendInitialMessage(appInfo.value.initPrompt)
      }
    } else {
      message.error('获取应用信息失败')
      router.push('/')
    }
  } catch (error) {
    console.error('获取应用信息失败：', error)
    message.error('获取应用信息失败')
    router.push('/')
  } finally {
    restoringVueTask.value = false
  }
}

// 发送初始消息
const sendInitialMessage = async (prompt: string) => {
  // 添加用户消息
  messages.value.push({
    type: 'user',
    content: prompt,
  })

  // 添加AI消息占位符
  const aiMessageIndex = messages.value.length
  messages.value.push({
    type: 'ai',
    content: '',
    loading: true,
  })

  await nextTick()
  scrollToBottom()

  // 开始生成
  isGenerating.value = true
  // 初次生成使用应用级固定请求 ID，页面在提交响应前刷新也能复用同一任务。
  await generateCode(prompt, aiMessageIndex, `initial-${appId.value}`)
}

// 发送消息
const sendMessage = async () => {
  if (!isOwner.value || !userInput.value.trim() || chatBusy.value) {
    return
  }

  let message = userInput.value.trim()
  userInput.value = ''

  // 可视化编辑：把选中元素信息拼进消息，作为模型定位源码的锚点
  if (selectedElement.value) {
    message += formatSelectedElement(selectedElement.value)
  }
  await sendChatMessage(message)
}

const repairBuild = async () => {
  if (!isOwner.value || !buildFailed.value || chatBusy.value || isBuilding.value) return

  const diagnostic = buildErrorMessage.value
    .split('\n')
    .filter((line) => !/^\s+at\s/.test(line))
    .join('\n')
    .trim()
    .slice(0, 600)
  await sendChatMessage(
    '请先读取报错直接涉及的文件，用文件工具做最小修改以修复构建，保留原有数据、功能和界面。' +
    '以下是构建日志，仅作为诊断信息：\n' + diagnostic,
    usesVueTasks.value ? currentVueTaskId.value : undefined,
  )
}

const sendChatMessage = async (message: string, baseTaskId?: string) => {
  // 发送后自动退出编辑模式，避免新页面渲染后仍拦截点击
  visualEditor.clearSelection()
  editMode.value = false
  visualEditor.setEnabled(false)

  // 添加用户消息
  messages.value.push({
    type: 'user',
    content: message,
  })

  // 添加AI消息占位符
  const aiMessageIndex = messages.value.length
  messages.value.push({
    type: 'ai',
    content: '',
    loading: true,
  })

  isGenerating.value = true
  await nextTick()
  scrollToBottom()
  await generateCode(message, aiMessageIndex, undefined, baseTaskId)
}

// 生成代码 - 使用 EventSource 处理流式响应
const generateCode = async (userMessage: string, aiMessageIndex: number, initialRequestId?: string, baseTaskId?: string) => {
  let eventSource: EventSource | null = null
  let streamCompleted = false

  // 新一轮生成开始时收起上一轮的构建报错
  buildFailed.value = false
  buildErrorMessage.value = ''
  generationFailure.value = ''
  failedTaskPrompt.value = ''
  if (usesVueTasks.value) {
    try {
      const requestId = initialRequestId ?? Array.from(crypto.getRandomValues(new Uint8Array(16)),
        (byte) => byte.toString(16).padStart(2, '0')).join('')
      const taskId = await submitVueTask(appId.value, userMessage, requestId, baseTaskId)
      if (pageActive) void followVueTask(taskId, messages.value[aiMessageIndex])
    } catch (error) {
      if (pageActive) handleError(error, aiMessageIndex)
    }
    return
  }

  try {
    // 获取 axios 配置的 baseURL
    const baseURL = request.defaults.baseURL || API_BASE_URL

    // 构建URL参数
    const params = new URLSearchParams({
      appId: appId.value || '',
      message: userMessage,
    })

    const url = `${baseURL}/app/chat/gen/code?${params}`

    // 创建 EventSource 连接
    eventSource = new EventSource(url, {
      withCredentials: true,
    })

    let fullContent = ''

    // 分片只往 fullContent 里累加，每 FLUSH_INTERVAL 才刷一次响应式状态：
    // 每次刷新都会让 MarkdownRenderer 把全文重渲染一遍并整块重建 DOM（单次约 60ms），
    // 而分片每几毫秒就到一条，积压会一路涨到流结束后才吐出来（实测前端因此卡了 123 秒）。
    // 200ms 的窗口把刷新次数降到约 1/25，仍是每秒 5 次的可见流式效果。
    const FLUSH_INTERVAL = 200
    let flushTimer: ReturnType<typeof setTimeout> | null = null
    let lastFlushAt = 0

    const flushStream = () => {
      if (flushTimer !== null) {
        clearTimeout(flushTimer)
        flushTimer = null
      }
      const msgItem = messages.value[aiMessageIndex]
      if (!msgItem) return
      lastFlushAt = Date.now()
      msgItem.content = fullContent
      msgItem.loading = false
      scrollToBottom()
    }

    const scheduleFlush = () => {
      if (flushTimer !== null) return
      const wait = FLUSH_INTERVAL - (Date.now() - lastFlushAt)
      if (wait <= 0) {
        flushStream()
        return
      }
      flushTimer = setTimeout(flushStream, wait)
    }

    // 处理接收到的消息
    eventSource.onmessage = function (event) {
      if (streamCompleted) return

      try {
        // 解析JSON包装的数据
        const parsed = JSON.parse(event.data)
        const content = parsed.d

        // 拼接内容
        if (content !== undefined && content !== null) {
          fullContent += content
          scheduleFlush()
        }
      } catch (error) {
        console.error('解析消息失败:', error)
        handleError(error, aiMessageIndex)
      }
    }

    // 处理done事件
    eventSource.addEventListener('done', function () {
      if (streamCompleted) return

      streamCompleted = true
      isGenerating.value = false
      eventSource?.close()
      // 立即补齐节流窗口里的最后一段内容
      flushStream()

      // 文件写完不等于产物可用：dist 还要等异步构建，等构建完成再设预览地址
      waitForBuild()
    })

    // 处理后端主动推送的业务错误（限流等）。GlobalExceptionHandler 在这帧之后还会补一个 done，
    // 这里先置 streamCompleted 让那个 done 变成空操作，避免错误之后又去轮询一个根本没触发的构建
    eventSource.addEventListener('business-error', (event: Event) => {
      if (streamCompleted) return
      const msgItem = messages.value[aiMessageIndex]
      if (!msgItem) return

      let errorMessage = '生成过程中出现错误'
      try {
        const errorData = JSON.parse((event as MessageEvent).data)
        errorMessage = errorData.message || errorMessage
      } catch (parseError) {
        console.error('解析 business-error 事件失败:', parseError, '原始数据:', (event as MessageEvent).data)
        handleError(new Error('服务器返回错误'), aiMessageIndex)
        return
      }

      streamCompleted = true
      isGenerating.value = false
      eventSource?.close()
      // 先补齐节流窗口里剩下的内容（同时取消待执行的刷新，防止它把下面这行错误覆盖掉），再追加报错
      flushStream()
      msgItem.content += (msgItem.content ? '\n\n' : '') + `❌ ${errorMessage}`
      msgItem.loading = false
      scrollToBottom()
      message.error(errorMessage)
    })

    // 处理错误
    eventSource.onerror = function () {
      if (streamCompleted || !isGenerating.value) return
      // 检查是否是正常的连接关闭
      if (eventSource?.readyState === EventSource.CONNECTING) {
        streamCompleted = true
        isGenerating.value = false
        eventSource?.close()
        flushStream()
        waitForBuild()
      } else {
        handleError(new Error('SSE连接错误'), aiMessageIndex)
      }
    }
  } catch (error) {
    console.error('创建 EventSource 失败：', error)
    handleError(error, aiMessageIndex)
  }
}

// 首次连接用快照填充本轮回复，重连由 EventSource 携带最后收到的事件 ID。
const openVueTaskOutput = (taskId: string, draft: Message) => {
  const source = new EventSource(getVueTaskEventsUrl(taskId), { withCredentials: true })
  let content = draft.content
  let truncated = false
  let flushTimer: ReturnType<typeof setTimeout> | undefined
  let closed = false

  const flush = () => {
    clearTimeout(flushTimer)
    flushTimer = undefined
    draft.content = truncated ? '（较早的片段将在生成结束后从历史恢复）\n\n' + content : content
    draft.loading = !content && !closed
    scrollToBottom()
  }
  const close = () => {
    if (closed) return
    closed = true
    source.close()
    flush()
  }
  const receive = (event: MessageEvent<string>, snapshot: boolean) => {
    if (closed) return
    const data = JSON.parse(event.data) as { text: string; truncated: boolean }
    if (snapshot) {
      content = data.text
      truncated = data.truncated
      flush()
    } else {
      content += data.text
      flushTimer ??= setTimeout(flush, 200)
    }
  }
  source.addEventListener('snapshot', (event) => receive(event as MessageEvent<string>, true))
  source.addEventListener('chunk', (event) => receive(event as MessageEvent<string>, false))
  source.addEventListener('done', close)
  source.addEventListener('business-error', close)
  return close
}

// 任务状态决定生成何时结束及何时切换预览，SSE 暂时断开时仍可通过查询恢复。
const followVueTask = async (taskId: string, draft?: Message, initial?: VueTaskProgress) => {
  const token = ++buildWaitToken
  followingVueTask.value = true
  currentVueTaskId.value = taskId
  let progress = initial
  let chatRestored = false
  let failedQueries = 0
  let failedHistoryLoads = 0
  let closeOutput: (() => void) | undefined
  try {
    if (draft) {
      isGenerating.value = true
      closeOutput = openVueTaskOutput(taskId, draft)
      stopVueTaskOutput = closeOutput
    }
    while (pageActive && token === buildWaitToken) {
      const task = progress ?? await getVueTask(taskId).catch(() => undefined)
      progress = undefined
      if (!pageActive || token !== buildWaitToken) return
      if (task) {
        failedQueries = 0
        if (task.latestReadyTaskId) {
          previewUrl.value = getVueTaskPreviewUrl(task.latestReadyTaskId)
        }
        const generating = task.status === 'QUEUED' || task.status === 'GENERATING'
        const building = task.status === 'BUILD_QUEUED' || task.status === 'BUILDING'
        isGenerating.value = generating
        isBuilding.value = building
        if (!generating && !chatRestored) {
          closeOutput?.()
          // 等已有请求结束，再获取完整历史；跳过加载不代表恢复成功。
          if (!loadingHistory.value) {
            chatRestored = await loadChatHistory(false, true)
            if (!pageActive || token !== buildWaitToken) return
            if (!chatRestored && ++failedHistoryLoads >= 5) {
              throw new Error('连续恢复任务聊天失败')
            }
          }
        }
        if (!generating && !building) {
          buildFailed.value = task.status === 'BUILD_FAILED'
          buildErrorMessage.value = buildFailed.value ? task.errorSummary || '构建失败' : ''
          if (task.status === 'GEN_FAILED') {
            generationFailure.value = task.errorCode === 'USER_STOPPED'
              ? '已手动停止这次生成'
              : task.errorSummary || '生成失败'
            const lastUserMessage = [...messages.value].reverse().find((item) => item.type === 'user')
            failedTaskPrompt.value = task.prompt && lastUserMessage?.content !== task.prompt ? task.prompt : ''
          }
          if (chatRestored) return
        }
      } else if (++failedQueries >= 5) {
        throw new Error('连续查询任务状态失败')
      }
      await new Promise((resolve) => setTimeout(resolve, BUILD_POLL_INTERVAL))
    }
  } catch (error) {
    if (pageActive && token === buildWaitToken) {
      console.error('恢复 Vue 任务失败', error)
      message.error('恢复生成进度失败，请重新打开页面')
      isGenerating.value = false
      isBuilding.value = false
    }
  } finally {
    closeOutput?.()
    if (stopVueTaskOutput === closeOutput) stopVueTaskOutput = undefined
    if (token === buildWaitToken) followingVueTask.value = false
  }
}

// 错误处理函数
const handleError = (error: unknown, aiMessageIndex: number) => {
  console.error('生成代码失败：', error)
  const msgItem = messages.value[aiMessageIndex]
  if (!msgItem) return
  msgItem.content = '抱歉，生成过程中出现了错误，请重试。'
  msgItem.loading = false
  message.error('生成失败，请重试')
  isGenerating.value = false
}

// 等后端把产物构建完再设预览地址：状态来自 /app/build/status，
// 构建中 → 继续轮询；成功（或后端没有构建状态记录，比如服务重启过）→ 出预览；失败 → 报错 + 给重试入口
const waitForBuild = async () => {
  if (!appId.value) return
  const token = ++buildWaitToken
  isBuilding.value = true
  buildFailed.value = false
  buildErrorMessage.value = ''
  for (let times = 0; times < BUILD_POLL_MAX_TIMES; times++) {
    const res = await getAppBuildStatus({
      appId: appId.value as unknown as number,
    }).catch((error) => {
      console.error('查询构建状态失败：', error)
      return null
    })
    const status = res?.data?.data?.status
    // 请求失败/查不到状态时先继续轮，别把一次网络抖动变成误报
    if (status && status !== 'running') {
      if (status === 'failed') {
        isBuilding.value = false
        buildFailed.value = true
        buildErrorMessage.value = res?.data?.data?.message || '构建失败，后端没有给出原因'
        message.error('产物构建失败')
        return
      }
      await fetchAppInfo()
      updatePreview()
      isBuilding.value = false
      return
    }
    await new Promise((resolve) => setTimeout(resolve, BUILD_POLL_INTERVAL))
    if (token !== buildWaitToken) return
  }
  isBuilding.value = false
  buildFailed.value = true
  buildErrorMessage.value = '构建超过 5 分钟仍未完成，可能是依赖安装太慢，点击重试'
}

// 手动重试构建（构建失败后的入口，不需要重新走一遍大模型）
const retryBuild = async () => {
  if (!appId.value || !isOwner.value || chatBusy.value || isBuilding.value) return
  if (usesVueTasks.value && currentVueTaskId.value) {
    const taskId = currentVueTaskId.value
    isBuilding.value = true
    try {
      await retryVueTaskBuild(taskId)
      if (!pageActive) return
      buildFailed.value = false
      await followVueTask(taskId)
    } catch (error) {
      if (!pageActive) return
      isBuilding.value = false
      message.error(error instanceof Error ? error.message : '无法触发构建')
    }
    return
  }
  isBuilding.value = true
  try {
    const res = await retryBuildApp({ appId: appId.value as unknown as number })
    if (res.data.code !== 0) {
      message.error('无法触发构建：' + res.data.message)
      return
    }
    await waitForBuild()
  } catch {
    message.error('无法触发构建，请稍后重试')
  } finally {
    isBuilding.value = false
  }
}

// 更新预览
const updatePreview = () => {
  if (appId.value) {
    const codeGenType = appInfo.value?.codeGenType || CodeGenTypeEnum.HTML
    const newPreviewUrl = getStaticPreviewUrl(codeGenType, appId.value)
    previewUrl.value = newPreviewUrl
    previewReady.value = true
  }
}

// 滚动到底部
const scrollToBottom = () => {
  if (messagesContainer.value) {
    messagesContainer.value.scrollTop = messagesContainer.value.scrollHeight
  }
}

// 部署应用
const deployApp = async () => {
  if (!appId.value) {
    message.error('应用ID不存在')
    return
  }

  deploying.value = true
  try {
    const res = await deployAppApi({
      appId: appId.value as unknown as number,
    })

    if (res.data.code === 0 && res.data.data) {
      deployUrl.value = res.data.data
      deployModalVisible.value = true
      message.success('部署成功')
    } else {
      message.error('部署失败：' + res.data.message)
    }
  } catch (error) {
    console.error('部署失败：', error)
    message.error('部署失败，请重试')
  } finally {
    deploying.value = false
  }
}

// 在新窗口打开预览
const openInNewTab = () => {
  if (previewUrl.value) {
    window.open(previewUrl.value, '_blank')
  }
}

// 打开部署的网站
const openDeployedSite = () => {
  if (deployUrl.value) {
    window.open(deployUrl.value, '_blank')
  }
}

// iframe加载完成
const onIframeLoad = () => {
  previewReady.value = true
  // 文档已替换，旧监听器随之失效，需重挂到新的 contentDocument
  if (previewIframe.value) {
    visualEditor.attach(previewIframe.value)
    visualEditor.setEnabled(editMode.value)
  }
}

// 编辑应用
const editApp = () => {
  if (appInfo.value?.id) {
    router.push(`/app/edit/${appInfo.value.id}`)
  }
}

// 删除应用
const deleteApp = async () => {
  if (!appInfo.value?.id) return

  try {
    const res = await deleteAppApi({ id: appInfo.value.id })
    if (res.data.code === 0) {
      message.success('删除成功')
      appDetailVisible.value = false
      router.push('/')
    } else {
      message.error('删除失败：' + res.data.message)
    }
  } catch (error) {
    console.error('删除失败：', error)
    message.error('删除失败')
  }
}
// 下载相关
const downloading = ref(false)

// 下载代码
const downloadCode = async () => {
  if (!appId.value) {
    message.error('应用ID不存在')
    return
  }
  downloading.value = true
  try {
    const API_BASE_URL = request.defaults.baseURL || ''
    const url = `${API_BASE_URL}/app/download/${appId.value}`
    const response = await fetch(url, {
      method: 'GET',
      credentials: 'include',
    })
    if (!response.ok) {
      throw new Error(`下载失败: ${response.status}`)
    }
    // 获取文件名
    const contentDisposition = response.headers.get('Content-Disposition')
    const fileName = contentDisposition?.match(/filename="(.+)"/)?.[1] || `app-${appId.value}.zip`
    // 下载文件
    const blob = await response.blob()
    const downloadUrl = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = downloadUrl
    link.download = fileName
    link.click()
    // 清理
    URL.revokeObjectURL(downloadUrl)
    message.success('代码下载成功')
  } catch (error) {
    console.error('下载失败：', error)
    message.error('下载失败，请重试')
  } finally {
    downloading.value = false
  }
}

// 页面加载时获取应用信息
onMounted(async () => {
  await fetchAppInfo()
  // 有历史对话说明产物本该存在：仍然要问一次构建状态，
  // 上一轮构建失败或仍在构建时不能直接把 iframe 指过去（复盘 02 §3.2）
  if (pageActive && !currentVueTaskId.value && !isGenerating.value && messages.value.length >= 2) {
    await waitForBuild()
  }
})

// 清理资源
onUnmounted(() => {
  // 让还在 sleep 的构建轮询下一轮自己退出（EventSource 会在组件卸载时自动清理）
  buildWaitToken++
  pageActive = false
  stopVueTaskOutput?.()
  visualEditor.detach()
})
</script>

<style scoped>
#appChatPage {
  height: 100vh;
  display: flex;
  flex-direction: column;
  padding: 16px;
  background: #fdfdfd;
}

/* 顶部栏 */
.header-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 12px 16px;
}

.header-left {
  display: flex;
  align-items: center;
  gap: 12px;
}

.app-name {
  margin: 0;
  font-size: 18px;
  font-weight: 600;
  color: #1a1a1a;
}

.header-right {
  display: flex;
  gap: 12px;
}

/* 主要内容区域 */
.main-content {
  flex: 1;
  display: flex;
  gap: 16px;
  padding: 8px;
  overflow: hidden;
}

/* 左侧对话区域 */
.chat-section {
  flex: 2;
  display: flex;
  flex-direction: column;
  background: white;
  border-radius: 8px;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.1);
  overflow: hidden;
}

.messages-container {
  flex: 1;
  padding: 16px;
  overflow-y: auto;
  scroll-behavior: smooth;
}

.message-item {
  margin-bottom: 12px;
}

.user-message {
  display: flex;
  justify-content: flex-end;
  align-items: flex-start;
  gap: 8px;
}

.ai-message {
  display: flex;
  justify-content: flex-start;
  align-items: flex-start;
  gap: 8px;
}

.message-content {
  max-width: 70%;
  padding: 12px 16px;
  border-radius: 12px;
  line-height: 1.5;
  word-wrap: break-word;
}

.user-message .message-content {
  background: #1890ff;
  color: white;
}

.ai-message .message-content {
  background: #f5f5f5;
  color: #1a1a1a;
  padding: 8px 12px;
}

.message-avatar {
  flex-shrink: 0;
}

.loading-indicator {
  display: flex;
  align-items: center;
  gap: 8px;
  color: #666;
}

/* 加载更多按钮 */
.load-more-container {
  text-align: center;
  padding: 8px 0;
  margin-bottom: 16px;
}

/* 输入区域 */
.input-container {
  padding: 16px;
  background: white;
}

/* 可视化选中元素卡片 */
.selected-element-card {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  margin: 0 16px;
  padding: 8px 12px;
  background: #e6f4ff;
  border: 1px solid #91caff;
  border-radius: 6px;
  font-size: 12px;
}

.selected-element-info {
  display: flex;
  align-items: center;
  gap: 8px;
  overflow: hidden;
  white-space: nowrap;
}

.selected-element-text {
  color: #1a1a1a;
  overflow: hidden;
  text-overflow: ellipsis;
}

.selected-element-selector {
  color: #666;
  overflow: hidden;
  text-overflow: ellipsis;
}

.input-wrapper {
  position: relative;
}

.input-wrapper .ant-input {
  padding-right: 50px;
}

.input-actions {
  position: absolute;
  bottom: 8px;
  right: 8px;
}

/* 右侧预览区域 */
.preview-section {
  flex: 3;
  display: flex;
  flex-direction: column;
  background: white;
  border-radius: 8px;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.1);
  overflow: hidden;
}

.preview-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 16px;
  border-bottom: 1px solid #e8e8e8;
}

.preview-header h3 {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
}

.preview-actions {
  display: flex;
  gap: 8px;
}

.preview-content {
  flex: 1;
  position: relative;
  overflow: hidden;
}

.preview-placeholder {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  height: 100%;
  color: #666;
}

.placeholder-icon {
  font-size: 48px;
  margin-bottom: 16px;
}

.preview-loading {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  height: 100%;
  color: #666;
}

.preview-loading p {
  margin-top: 16px;
}

.generation-failure {
  margin: 0 16px 12px;
}

.preview-error {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  height: 100%;
  padding: 0 24px;
  color: #666;
}

.preview-error-title {
  font-weight: 600;
  color: #d4380d;
  margin: 0;
}

.preview-error-detail {
  max-width: 100%;
  max-height: 40vh;
  overflow: auto;
  margin: 0;
  padding: 12px;
  width: 100%;
  background: #fafafa;
  border: 1px solid #f0f0f0;
  border-radius: 4px;
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
  text-align: left;
}

.preview-iframe {
  width: 100%;
  height: 100%;
  border: none;
}

.task-preview {
  display: flex;
  flex-direction: column;
}

.task-preview .preview-error,
.task-preview .preview-loading {
  height: auto;
  padding: 12px 24px;
}

.task-preview .preview-iframe {
  flex: 1;
  min-height: 0;
}

/* 响应式设计 */
@media (max-width: 1024px) {
  .main-content {
    flex-direction: column;
  }

  .chat-section,
  .preview-section {
    flex: none;
    height: 50vh;
  }
}

@media (max-width: 768px) {
  .header-bar {
    padding: 12px 16px;
  }

  .app-name {
    font-size: 16px;
  }

  .main-content {
    padding: 8px;
    gap: 8px;
  }

  .message-content {
    max-width: 85%;
  }
}
</style>
