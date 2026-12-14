import request from '@/request'
import { API_BASE_URL } from '@/config/env'

export interface VueTaskProgress {
  taskId: string
  prompt?: string
  status: 'QUEUED' | 'GENERATING' | 'BUILD_QUEUED' | 'BUILDING'
    | 'READY' | 'NO_CHANGE' | 'GEN_FAILED' | 'BUILD_FAILED'
  errorSummary?: string
  errorCode?: string
  latestReadyTaskId?: string
}

interface TaskResponse<T> {
  code: number
  message: string
  data: T
}

/** 受理任务并返回字符串 ID，供后续查询和订阅使用。 */
export async function submitVueTask(appId: string, prompt: string, requestId: string, baseTaskId?: string) {
  const { data } = await request.post<TaskResponse<string>>('/vue-tasks', { appId, prompt, requestId, baseTaskId })
  if (data.code !== 0 || !data.data) throw new Error(data.message || '提交生成任务失败')
  return data.data
}

/** 读取应用最新任务，页面重开时用它恢复任务 ID。 */
export async function getLatestVueTask(appId: string) {
  const { data } = await request.get<TaskResponse<VueTaskProgress | null>>('/vue-tasks/latest', {
    params: { appId },
  })
  if (data.code !== 0) throw new Error(data.message || '查询最新任务失败')
  return data.data
}

/** 读取持久化状态及最近可预览的任务版本。 */
export async function getVueTask(taskId: string) {
  const { data } = await request.get<TaskResponse<VueTaskProgress>>(`/vue-tasks/${taskId}`)
  if (data.code !== 0) throw new Error(data.message || '查询任务失败')
  return data.data
}

/** 重新排队同一任务的构建阶段。 */
export async function retryVueTaskBuild(taskId: string) {
  const { data } = await request.post<TaskResponse<boolean>>(`/vue-tasks/${taskId}/retry-build`)
  if (data.code !== 0) throw new Error(data.message || '重新构建失败')
}

/** 浏览器用已受理任务 ID 订阅输出。 */
export function getVueTaskEventsUrl(taskId: string) {
  return `${API_BASE_URL}/vue-tasks/${taskId}/events`
}

/** 预览目录以斜杠结尾，使相对资源路径落在同一任务版本。 */
export function getVueTaskPreviewUrl(taskId: string) {
  return `${API_BASE_URL}/vue-tasks/${taskId}/preview/`
}
