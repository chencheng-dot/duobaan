<script setup>
import { ref, reactive, computed, nextTick, onMounted, onBeforeUnmount, watch } from 'vue'
import {
  chatStream,
  parseTasks,
  bulkCreateTasks,
  getChatHistory,
  getConversationMessages,
  generateImage,
  generateSpeech,
  transcribeAudio,
  generateVideo,
  pollTask,
  getModelsOverview,
  activateApiProfile
} from '../api'

const props = defineProps({
  mode: { type: String, default: 'WORK' }, // WORK | DOPAMINE
  title: { type: String, default: '大模型对话' },
  placeholder: { type: String, default: '输入你的需求…' },
  /** 工作区会话 id：非空时按会话加载/发送；为空保持旧版按 mode 历史（多巴胺页等） */
  conversationId: { type: Number, default: null }
})

const emit = defineEmits(['tasks-created', 'conversation-updated'])

// ================= 模型选择器 =================
/**
 * 聊天页顶部只有一个「模型」下拉，列出设置页里所有 AI 模型（按能力分组）。
 * 点选某个模型 = 把它设为该能力的默认（后端 activate 接口，同类只保留一个默认）。
 *
 * 发送时按内容自动路由（避免用户先手动切 Tab 再说话）：
 *   「画一只猫」      → 图片模型
 *   「生成一段视频」  → 视频模型
 *   「朗读这段话」    → 语音模型
 *   其余              → 文本模型
 * 该能力一个模型都没配时，前端直接回「你还没有「X模型」哦」，不浪费一次网络请求；
 * 配置了但 Key 失效等系统性问题仍交给后端返回的友好文案。
 */
const CAP_ORDER = [
  { type: 'LLM',       key: 'cap-text',      label: '文本' },
  { type: 'IMAGE',     key: 'cap-image',     label: '图片' },
  { type: 'AUDIO',     key: 'cap-audio',     label: '语音' },
  { type: 'VIDEO',     key: 'cap-video',     label: '视频' }
]

/** 来源 JSON（后端存的是 JSON 字符串）→ 规范化数组 */
function normalizeSources(raw) {
  let list = raw
  if (typeof raw === 'string') {
    try { list = JSON.parse(raw) } catch (_) { list = [] }
  }
  if (!Array.isArray(list)) return []
  return list.filter((s) => s && typeof s === 'object').map((s) => ({
    kbId: s.kbId,
    kbName: s.kbName || '知识库',
    chunkId: s.chunkId,
    content: s.content || '',
    score: typeof s.score === 'number' ? s.score : Number(s.score) || 0
  }))
}

/** 把回答拆成普通文本片段与 [n] 引用角标（只认已存在的来源编号，越界原样当文本） */
function contentParts(m) {
  const text = m.content || ''
  if (m.role !== 'assistant' || !m.sources || !m.sources.length) {
    return [{ type: 'text', text }]
  }
  const parts = []
  const re = /\[(\d{1,2})\]/g
  let last = 0
  let match
  while ((match = re.exec(text)) !== null) {
    const n = Number(match[1])
    if (n < 1 || n > m.sources.length) continue
    if (match.index > last) parts.push({ type: 'text', text: text.slice(last, match.index) })
    parts.push({ type: 'cite', n })
    last = match.index + match[0].length
  }
  if (last < text.length) parts.push({ type: 'text', text: text.slice(last) })
  return parts.length ? parts : [{ type: 'text', text }]
}

function openSource(m, n) {
  if (!m.sources || !m.sources[n - 1]) return
  m.activeSource = n
  m.showSources = true
}

const models = ref([])           // 全量 AI 模型（apiKey 已打码）
const modelMenuOpen = ref(false)
// 只有「转写」需要显式切换（要先选文件）；其余场景一律 AUTO 自动路由。
const mediaMode = ref('AUTO')
const asrFile = ref(null)
const asrFileName = ref('')

/** 顶部下拉当前展示的文本模型名（没有则提示未配置） */
const currentModelLabel = computed(() => {
  const active = models.value.find((m) => m.profileType === 'LLM' && m.isActive)
  if (active) return active.name || active.model || '文本模型'
  return '未配置文本模型'
})

/** 按能力分组，空组也保留（让用户看到「这一类还没配」） */
const modelGroups = computed(() =>
  CAP_ORDER.map((c) => ({
    ...c,
    items: models.value.filter((m) => m.profileType === c.type)
  }))
)

/** 拉模型列表；失败不阻塞聊天（下拉显示未配置，发送时后端仍会给友好提示） */
async function loadModels() {
  try {
    const res = await getModelsOverview()
    models.value = Array.isArray(res?.ai) ? res.ai : []
  } catch (e) {
    console.warn('[ChatPanel] 加载模型列表失败：', e.message)
    models.value = []
  }
}

/** 点选下拉里的模型 → 设为该能力默认 */
async function selectModel(m) {
  modelMenuOpen.value = false
  if (!m || m.isActive) return
  try {
    await activateApiProfile(m.id)
    await loadModels()
  } catch (e) {
    console.warn('[ChatPanel] 切换默认模型失败：', e.message)
  }
}

function hasCapability(type) {
  return models.value.some((m) => m.profileType === type)
}

/** 该能力有模型但没有默认的，顺手激活第一条（后端同类只保留一个 active） */
async function ensureActive(type) {
  const list = models.value.filter((m) => m.profileType === type)
  if (!list.length) return false
  if (list.some((m) => m.isActive)) return true
  try {
    await activateApiProfile(list[0].id)
    await loadModels()
    return true
  } catch (e) {
    console.warn('[ChatPanel] 激活模型失败：', e.message)
    return false
  }
}

/**
 * 意图识别：只认明确的动作描述，避免「视频脚本」「海报文案」这类写作需求被误判。
 * 顺序：先排除文案类 → 视频 → 图片 → 朗读 → 文本。
 */
function detectIntent(text) {
  const t = text.trim()
  if (/(脚本|文案|方案|大纲|字幕稿|提示词)/.test(t)) return 'TEXT'
  if (/(生成|制作|做|拍|来).{0,8}(视频|短片|动画)|视频.{0,6}(生成|制作)/.test(t)) return 'VIDEO'
  if (/(画|绘制|生成|制作|做|来).{0,8}(图|插画|海报|壁纸|头像|logo)|来(一)?张图|^请?(帮我)?画(?!风|面|质|法|笔)/.test(t)) return 'IMAGE'
  if (/^(朗读|念一下|读一下|读一遍|帮我读|用语音说)/.test(t)) return 'TTS'
  return 'TEXT'
}

/** 缺模型时的统一回复（与后端 MediaService/LlmGatewayService 文案同款） */
function pushMissingHint(intent, text) {
  const label = { IMAGE: '图片', VIDEO: '视频', TTS: '语音' }[intent] || '对应'
  messages.value.push({ id: nextMsgId(), role: 'user', content: text })
  input.value = ''
  messages.value.push({
    id: nextMsgId(),
    role: 'assistant',
    content: `你还没有「${label}模型」哦～ 去「设置 → AI 模型」添加一个${label}模型，就能用了。`
  })
  scrollToBottom()
}

// ================= 消息 / 对话状态 =================
const messages = ref([])
const input = ref('')
const loading = ref(false)
const listEl = ref(null)
const fileInputRef = ref(null)
// 聊天附件（待发送）：{ kind:'IMAGE'|'FILE'|'AUDIO', name, mime, content, preview? }
const pendingAttachments = ref([])
const attachFileInputRef = ref(null)
const attachImageInputRef = ref(null)
const attachAudioInputRef = ref(null)
let abortFn = null
// 流式序号：切换 props.mode（或再次发送）后旧流的 onDelta/onDone/onError 会被丢弃，
// 避免旧流增量写进新会话（同 TopBar.vue 里 weatherSeq 的写法）。
let streamSeq = 0

// 稳定消息 id：历史里没有 id，用本地自增序号补一个，给 v-for :key 用
let msgSeq = 0
function nextMsgId() { return `m${++msgSeq}` }

// 拆单结果（待确认/已确认）
const parsedTasks = ref([])
const parsing = ref(false)
const saving = ref(false)

async function scrollToBottom() {
  await nextTick()
  if (listEl.value) listEl.value.scrollTop = listEl.value.scrollHeight
}

/** 解析 chat_message 的富内容：约定前缀 %%RICH_MEDIA%% + JSON */
function parseContent(raw) {
  if (typeof raw !== 'string') return { text: raw ?? '', rich: null }
  if (!raw.startsWith('%%RICH_MEDIA%%')) return { text: raw, rich: null }
  try {
    const json = raw.slice('%%RICH_MEDIA%%'.length)
    const obj = JSON.parse(json)
    return { text: obj.text || '', rich: obj }
  } catch (_) {
    return { text: raw, rich: null }
  }
}

/** 附件元数据归一化（历史里存的是 JSON 字符串，本地待发送是数组） */
function normalizeAttachments(raw) {
  let list = raw
  if (typeof raw === 'string') {
    try { list = JSON.parse(raw) } catch (_) { list = [] }
  }
  if (!Array.isArray(list)) return []
  return list.filter((a) => a && typeof a === 'object').map((a) => ({
    kind: String(a.kind || 'FILE').toUpperCase(),
    name: a.name || '附件',
    mime: a.mime || '',
    preview: a.preview || ''
  }))
}

async function loadHistoryForView() {
  try {
    const list = props.conversationId
      ? await getConversationMessages(props.conversationId, 200)
      : await getChatHistory(props.mode, 50)
    messages.value = []
    if (Array.isArray(list) && list.length) {
      messages.value = list.map((m) => {
        const { text, rich } = parseContent(m.content ?? '')
        return {
          id: nextMsgId(),
          role: m.role || 'assistant',
          content: text,
          rich,
          sources: normalizeSources(m.sources),
          attachments: normalizeAttachments(m.attachments),
          showSources: false,
          activeSource: 0,
          streaming: false
        }
      })
      // 恢复 pending 状态的富媒体消息的自动轮询
      for (const bubble of messages.value) {
        if (bubble.rich && bubble.rich.payload && bubble.rich.payload.status === 'pending'
            && bubble.rich.payload.profileId && bubble.rich.payload.message) {
          const taskId = extractTaskId(bubble.rich.payload.message)
          if (taskId) {
            bubble.content = '⏳ 继续生成中（页面已刷新，恢复轮询）…'
            startPolling(bubble, taskId, bubble.rich.payload.profileId, bubble.rich.kind)
          }
        }
      }
      await scrollToBottom()
    }
  } catch (e) {
    console.warn('[ChatPanel] 加载对话历史失败：', e.message)
  }
}

/** 组件挂载时拉取历史恢复；切换会话时中止当前流并重新加载 */
onMounted(async () => {
  loadModels()
  await loadHistoryForView()
})

watch(() => props.conversationId, async (nid, oid) => {
  if (nid === oid) return
  streamSeq++
  if (abortFn) { try { abortFn() } catch (_) { /* 忽略 */ } abortFn = null }
  loading.value = false
  parsedTasks.value = []
  pendingAttachments.value = []
  input.value = ''
  await loadHistoryForView()
})

// ================= Blob URL 生命周期 =================
// 每条 TTS 音频只在「生成完成时」算一次 ObjectURL 并缓存在气泡上，
// 模板直接读 m.audioUrl（不再每次渲染都调用 audioSrc() 造新 URL）；
// 组件卸载时统一 revoke，避免内存泄漏（全项目其它地方均无 revokeObjectURL）。
const blobUrls = new Set()

// 异步任务轮询表：bubble -> timer。声明提前，供 onBeforeUnmount 清理使用。
const activePollers = new Map()

function makeAudioUrl(payload) {
  if (!payload || !payload.audioBytes) return ''
  try {
    const bytes = Uint8Array.from(atob(payload.audioBytes), (c) => c.charCodeAt(0))
    const blob = new Blob([bytes], { type: payload.audioMime || 'audio/mpeg' })
    const url = URL.createObjectURL(blob)
    blobUrls.add(url)
    return url
  } catch (_) {
    return ''
  }
}

/** 替换/清空某气泡的音频时，先释放旧 URL */
function setAudioUrl(bubble, url) {
  if (bubble.audioUrl && bubble.audioUrl !== url) {
    URL.revokeObjectURL(bubble.audioUrl)
    blobUrls.delete(bubble.audioUrl)
  }
  bubble.audioUrl = url || ''
}

onBeforeUnmount(() => {
  // 1) 中止进行中的流
  streamSeq++
  if (abortFn) { try { abortFn() } catch (_) { /* 忽略 */ } abortFn = null }
  // 2) 清掉所有异步任务轮询定时器
  for (const timer of activePollers.values()) clearInterval(timer)
  activePollers.clear()
  // 3) 释放所有缓存过的 Blob URL
  for (const url of blobUrls) URL.revokeObjectURL(url)
  blobUrls.clear()
})

// ================= 附件：文件 / 图片 / 语音 =================
const MAX_IMAGE_BYTES = 5 * 1024 * 1024
const MAX_TEXT_FILE_BYTES = 512 * 1024
const MAX_AUDIO_BYTES = 20 * 1024 * 1024
const TEXT_EXTS = ['txt', 'md', 'markdown', 'csv', 'json', 'yaml', 'yml', 'log', 'xml', 'html', 'htm', 'js', 'ts', 'vue', 'java', 'py', 'sql', 'css']
const IMAGE_MIMES = ['image/png', 'image/jpeg', 'image/webp', 'image/gif']
const AUDIO_EXTS = ['mp3', 'wav', 'm4a', 'webm', 'ogg', 'flac', 'aac']

function fileExt(name) {
  const i = (name || '').lastIndexOf('.')
  return i >= 0 ? name.slice(i + 1).toLowerCase() : ''
}

function pushAttachmentHint(text) {
  messages.value.push({ id: nextMsgId(), role: 'assistant', content: text, degraded: true })
  scrollToBottom()
}

function addPendingAttachment(att) {
  if (pendingAttachments.value.length >= 6) {
    pushAttachmentHint('一次最多发送 6 个附件哦～')
    return false
  }
  pendingAttachments.value.push(att)
  return true
}

function removePendingAttachment(i) {
  pendingAttachments.value.splice(i, 1)
}

function readAsDataURL(file) {
  return new Promise((resolve, reject) => {
    const r = new FileReader()
    r.onload = () => resolve(String(r.result || ''))
    r.onerror = () => reject(new Error('读取图片失败'))
    r.readAsDataURL(file)
  })
}

function readAsText(file) {
  return new Promise((resolve, reject) => {
    const r = new FileReader()
    r.onload = () => resolve(String(r.result || ''))
    r.onerror = () => reject(new Error('读取文件失败'))
    r.readAsText(file, 'utf-8')
  })
}

function pickAttach(kind) {
  if (loading.value) return
  if (kind === 'IMAGE') attachImageInputRef.value && attachImageInputRef.value.click()
  else if (kind === 'AUDIO') attachAudioInputRef.value && attachAudioInputRef.value.click()
  else attachFileInputRef.value && attachFileInputRef.value.click()
}

async function onImagePicked(e) {
  const files = Array.from(e.target.files || [])
  e.target.value = ''
  for (const f of files) {
    if (!IMAGE_MIMES.includes(f.type)) {
      pushAttachmentHint('图片只支持 PNG / JPG / WEBP / GIF 格式哦～')
      continue
    }
    if (f.size > MAX_IMAGE_BYTES) {
      pushAttachmentHint('图片太大了（上限 5MB）：' + f.name)
      continue
    }
    if (pendingAttachments.value.length >= 6) {
      pushAttachmentHint('一次最多发送 6 个附件哦～')
      break
    }
    try {
      const dataUrl = await readAsDataURL(f)
      addPendingAttachment({
        kind: 'IMAGE', name: f.name || 'image.png', mime: f.type, content: dataUrl, preview: dataUrl
      })
    } catch (err) {
      pushAttachmentHint(err.message || '读取图片失败')
    }
  }
}

async function onAttachFilePicked(e) {
  const files = Array.from(e.target.files || [])
  e.target.value = ''
  for (const f of files) {
    const ext = fileExt(f.name)
    if (!TEXT_EXTS.includes(ext)) {
      pushAttachmentHint(`当前文本模型不支持读取该文件类型（.${ext || '未知'}）：${f.name}。请上传 ${TEXT_EXTS.slice(0, 6).join('/')} 等文本文件，或图片/语音。`)
      continue
    }
    if (f.size > MAX_TEXT_FILE_BYTES) {
      pushAttachmentHint('文本文件太大了（上限 512KB）：' + f.name)
      continue
    }
    try {
      const text = await readAsText(f)
      if (text.length > 200000) {
        pushAttachmentHint('文件内容过长（上限 200000 字符）：' + f.name)
        continue
      }
      if (!addPendingAttachment({ kind: 'FILE', name: f.name, mime: f.type || 'text/plain', content: text })) break
    } catch (err) {
      pushAttachmentHint(err.message || '读取文件失败')
    }
  }
}

async function onAttachAudioPicked(e) {
  const f = (e.target.files || [])[0]
  e.target.value = ''
  if (!f) return
  const ext = fileExt(f.name)
  if (!AUDIO_EXTS.includes(ext)) {
    pushAttachmentHint('语音只支持 mp3 / wav / m4a / webm / ogg / flac / aac 格式哦～')
    return
  }
  if (f.size > MAX_AUDIO_BYTES) {
    pushAttachmentHint('语音文件太大了（上限 20MB）：' + f.name)
    return
  }
  if (!hasCapability('AUDIO')) {
    pushAttachmentHint('你还没有「语音模型」哦～ 去「设置 → AI 模型」添加一个语音模型，就能识别语音了。')
    return
  }
  if (!(await ensureActive('AUDIO'))) {
    pushAttachmentHint('你还没有「语音模型」哦～ 去「设置 → AI 模型」添加一个语音模型，就能识别语音了。')
    return
  }
  try {
    const res = await transcribeAudio(f, props.mode, false)
    if (res.status === 'succeeded' && res.text && res.text.trim()) {
      addPendingAttachment({
        kind: 'AUDIO', name: f.name || '语音', mime: f.type || 'audio/mpeg', content: res.text.trim()
      })
    } else {
      pushAttachmentHint(res.error || '当前语音模型未能识别这段语音，请换一段音频再试。')
    }
  } catch (err) {
    pushAttachmentHint('语音转写异常：' + (err.message || '请稍后重试'))
  }
}

// ================= 统一发送入口 =================
async function sendText() {
  const text = input.value.trim()
  if (loading.value) return
  if (mediaMode.value === 'ASR') return // 转写要先选文件，走文件按钮
  const hasAttachments = pendingAttachments.value.length > 0
  if (!text && !hasAttachments) return

  // 带附件时不做「画图/视频」意图路由（附件走文本模型的多模态对话）
  const intent = hasAttachments ? 'TEXT' : detectIntent(text)
  if (intent === 'TEXT') return sendTextLLM(text)

  const type = intent === 'TTS' ? 'AUDIO' : intent
  if (!hasCapability(type)) return pushMissingHint(intent, text)
  if (!(await ensureActive(type))) return pushMissingHint(intent, text)

  switch (intent) {
    case 'IMAGE': return doImage(text)
    case 'TTS':   return doTTS(text)
    case 'VIDEO': return doVideo(text)
    default:      return sendTextLLM(text)
  }
}

/** 普通文本模型流式对话（也是「智能」Tab 的默认行为） */
async function sendTextLLM(text) {
  const attachments = pendingAttachments.value.map((a) => ({
    kind: a.kind, name: a.name, mime: a.mime || '', content: a.content
  }))
  messages.value.push({
    id: nextMsgId(),
    role: 'user',
    content: text || '请查看我发送的附件。',
    attachments: pendingAttachments.value.map((a) => ({
      kind: a.kind, name: a.name, mime: a.mime || '', preview: a.preview || ''
    }))
  })
  pendingAttachments.value = []
  input.value = ''
  loading.value = true
  const bubble = reactive({
    id: nextMsgId(), role: 'assistant', content: '',
    sources: [], showSources: false, activeSource: 0,
    error: '', streaming: true
  })
  messages.value.push(bubble)
  await scrollToBottom()

  const seq = ++streamSeq
  abortFn = chatStream(text, props.mode, {
    conversationId: props.conversationId || null,
    attachments: attachments.length ? attachments : null,
    onSources: (list) => {
      if (seq !== streamSeq) return
      bubble.sources = normalizeSources(list)
    },
    onDelta: (delta) => {
      if (seq !== streamSeq) return
      bubble.content += delta
      scrollToBottom()
    },
    onDone: () => {
      if (seq !== streamSeq) return
      bubble.streaming = false
      loading.value = false
      abortFn = null
      if (props.conversationId) emit('conversation-updated')
      scrollToBottom()
    },
    onError: (msg) => {
      if (seq !== streamSeq) return
      // 错误单独显示，不混入助手正文（与后端入库内容保持一致）
      bubble.error = msg || '生成失败，请稍后重试'
      bubble.streaming = false
      bubble.degraded = true
      loading.value = false
      abortFn = null
      if (props.conversationId) emit('conversation-updated')
      scrollToBottom()
    }
  })
}

function stop() {
  streamSeq++            // 作废当前流序号：abort 触发的 onDone 不会再改写状态
  if (abortFn) { try { abortFn() } catch (_) { /* 忽略 */ } }
  abortFn = null
  loading.value = false
  const last = messages.value[messages.value.length - 1]
  if (last && last.streaming) {
    last.streaming = false
    last.stopped = true
  }
}

// ================= IMAGE 文生图 =================
async function doImage(prompt) {
  loading.value = true
  messages.value.push({ id: nextMsgId(), role: 'user', content: '【文生图】' + prompt })
  input.value = ''
  const bubble = reactive({ id: nextMsgId(), role: 'assistant', content: '🎨 生图中，请稍候…', loading: true })
  messages.value.push(bubble)
  await scrollToBottom()
  try {
    const res = await generateImage({ prompt, size: '1024x1024', n: 1, mode: props.mode })
    bubble.loading = false
    if (res.status === 'succeeded') {
      bubble.content = '🎨 生成完成（点击图片可新标签页打开）'
      bubble.rich = { kind: 'IMAGE', payload: res, text: bubble.content }
    } else if (res.status === 'pending') {
      bubble.content = '⏳ 图片生成中（异步任务已提交，约 10~30 秒）…'
      bubble.rich = { kind: 'IMAGE', payload: res, text: bubble.content }
      // 自动轮询 Dashscope 异步任务（每 5 秒查一次，最多 12 次 = 60 秒）
      if (res.profileId && res.message) {
        const taskId = extractTaskId(res.message)
        if (taskId) startPolling(bubble, taskId, res.profileId, 'IMAGE')
      }
    } else {
      bubble.content = res.error || '生图失败'
      bubble.degraded = true
    }
  } catch (e) {
    bubble.loading = false
    bubble.content = '生图异常：' + e.message
    bubble.degraded = true
  } finally {
    loading.value = false
    scrollToBottom()
  }
}

// 从 Dashscope pending 消息中提取 task_id
function extractTaskId(message) {
  if (!message) return null
  const m = message.match(/task_id[=:]\s*([a-f0-9-]+)/i)
  return m ? m[1] : null
}

// 自动轮询异步任务状态
function startPolling(bubble, taskId, profileId, kind) {
  if (activePollers.has(bubble)) return
  let count = 0
  const maxAttempts = 12
  const timer = setInterval(async () => {
    count++
    try {
      const res = await pollTask({ taskId, profileId, kind })
      if (res.status === 'succeeded' && res.items && res.items.length) {
        clearInterval(timer)
        activePollers.delete(bubble)
        bubble.content = kind === 'VIDEO'
          ? '🎬 视频生成完成（点击可在新标签页播放）'
          : '🎨 生成完成（点击图片可新标签页打开）'
        bubble.rich = { kind, payload: res, text: bubble.content }
        // 结果只在本地 state 里生效；不在这里发 GET /api/llm/history
        // （GET 没有写入能力，既不能"同步到后端数据库"，也只会白白多一次请求）。
        scrollToBottom()
      } else if (res.status === 'degraded' || res.error) {
        clearInterval(timer)
        activePollers.delete(bubble)
        bubble.content = '❌ 生成失败：' + (res.error || res.message || '未知错误')
        bubble.degraded = true
        scrollToBottom()
      } else {
        // 仍在处理中，更新提示
        bubble.content = `⏳ 图片生成中（第 ${count} 次查询，状态：${res.message || res.status}）…`
      }
    } catch (e) {
      // 轮询出错不停止，继续重试
    }
    if (count >= maxAttempts) {
      clearInterval(timer)
      activePollers.delete(bubble)
      bubble.content = '⏰ 生成超时（60秒），请稍后刷新页面查看结果'
      scrollToBottom()
    }
  }, 5000)
  activePollers.set(bubble, timer)
}

// ================= TTS 文生语音 =================
async function doTTS(text) {
  loading.value = true
  messages.value.push({ id: nextMsgId(), role: 'user', content: '【朗读】' + text })
  input.value = ''
  const bubble = reactive({ id: nextMsgId(), role: 'assistant', content: '🔊 合成语音中…', loading: true })
  messages.value.push(bubble)
  await scrollToBottom()
  try {
    const res = await generateSpeech({ input: text, voice: 'alloy', format: 'mp3', speed: 1.0, mode: props.mode })
    bubble.loading = false
    if (res.status === 'succeeded') {
      bubble.content = '🔊 朗读完成（点击音频播放）'
      bubble.rich = { kind: 'AUDIO_TTS', payload: res, text: bubble.content }
      setAudioUrl(bubble, makeAudioUrl(res))   // 只在这里算一次 ObjectURL 并缓存
    } else {
      bubble.content = res.error || '合成失败'
      bubble.degraded = true
    }
  } catch (e) {
    bubble.loading = false
    bubble.content = 'TTS 异常：' + e.message
    bubble.degraded = true
  } finally {
    loading.value = false
    scrollToBottom()
  }
}

// ================= ASR 语音转写 =================
function openFilePicker() {
  if (fileInputRef.value) fileInputRef.value.click()
}
function onFilePicked(e) {
  const f = e.target.files && e.target.files[0]
  if (!f) return
  asrFile.value = f
  asrFileName.value = f.name
}
async function runASR() {
  if (!asrFile.value || loading.value) return
  const theFile = asrFile.value
  const theName = asrFileName.value
  loading.value = true
  messages.value.push({ id: nextMsgId(), role: 'user', content: '【语音转写】' + theName })
  const bubble = reactive({ id: nextMsgId(), role: 'assistant', content: '🎙 转写中…', loading: true })
  messages.value.push(bubble)
  asrFile.value = null
  asrFileName.value = ''
  if (fileInputRef.value) fileInputRef.value.value = ''
  await scrollToBottom()
  try {
    const res = await transcribeAudio(theFile, props.mode)
    bubble.loading = false
    if (res.status === 'succeeded' && res.text) {
      bubble.content = '🎙 转写结果：\n' + res.text
    } else {
      bubble.content = res.error || '转写失败（未返回文本）'
      bubble.degraded = true
    }
  } catch (e) {
    bubble.loading = false
    bubble.content = '转写异常：' + e.message
    bubble.degraded = true
  } finally {
    loading.value = false
    scrollToBottom()
  }
}

// ================= VIDEO 文生视频 =================
async function doVideo(prompt) {
  loading.value = true
  messages.value.push({ id: nextMsgId(), role: 'user', content: '【文生视频】' + prompt })
  input.value = ''
  const bubble = reactive({ id: nextMsgId(), role: 'assistant', content: '🎬 视频生成中（较慢约 1~3 分钟）…', loading: true })
  messages.value.push(bubble)
  await scrollToBottom()
  try {
    const res = await generateVideo({ prompt, seconds: 5, ratio: '16:9', mode: props.mode })
    bubble.loading = false
    if (res.status === 'succeeded') {
      bubble.content = '🎬 视频生成完成'
      bubble.rich = { kind: 'VIDEO', payload: res, text: bubble.content }
    } else if (res.status === 'pending') {
      bubble.content = '⏳ 视频仍在排队处理中（异步任务已提交，请稍候）'
      bubble.rich = { kind: 'VIDEO', payload: res, text: bubble.content }
      // 视频异步任务自动轮询
      if (res.profileId && res.message) {
        const taskId = extractTaskId(res.message)
        if (taskId) startPolling(bubble, taskId, res.profileId, 'VIDEO')
      }
    } else {
      bubble.content = res.error || '生成失败'
      bubble.degraded = true
    }
  } catch (e) {
    bubble.loading = false
    bubble.content = '视频生成异常：' + e.message
    bubble.degraded = true
  } finally {
    loading.value = false
    scrollToBottom()
  }
}

// ================= 富媒体渲染辅助 =================
function imageSrc(item) {
  if (item && item.url) return item.url
  if (item && item.b64Data) return `data:image/png;base64,${item.b64Data}`
  return ''
}
function videoSrc(item) { return item && item.url ? item.url : '' }

// ================= 拆单（保留原 WORK 模式功能） =================
async function parseCurrent() {
  const text = input.value.trim()
  if (!text || parsing.value) return
  parsing.value = true
  try {
    const list = await parseTasks(text, 'TODAY')
    parsedTasks.value = list
  } catch (e) {
    parsedTasks.value = []
    messages.value.push({
      id: nextMsgId(),
      role: 'assistant',
      content: '拆单失败：' + e.message,
      degraded: true
    })
    await scrollToBottom()
  } finally {
    parsing.value = false
  }
}
function removeParsed(i) { parsedTasks.value.splice(i, 1) }
async function saveParsed() {
  if (!parsedTasks.value.length || saving.value) return
  saving.value = true
  try {
    const tasks = parsedTasks.value.map((t) => ({
      title: t.title,
      group: t.group,
      category: 'WORK'
    }))
    const created = await bulkCreateTasks(tasks)
    parsedTasks.value = []
    emit('tasks-created', created)
    messages.value.push({
      id: nextMsgId(),
      role: 'assistant',
      content: `已把 ${created.length} 条任务写入流程表。`
    })
    await scrollToBottom()
  } catch (e) {
    messages.value.push({
      id: nextMsgId(),
      role: 'assistant',
      content: '批量写入失败：' + e.message,
      degraded: true
    })
    await scrollToBottom()
  } finally {
    saving.value = false
  }
}

function onKey(e) {
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault()
    if (mediaMode.value === 'ASR') {
      runASR()
    } else {
      sendText()
    }
  }
}
function onMainBtnClick() {
  if (mediaMode.value === 'ASR') {
    if (asrFile.value) runASR()
  } else {
    sendText()
  }
}
function sendDisabled() {
  if (loading.value) return true
  if (mediaMode.value === 'ASR') return !asrFile.value
  return !input.value.trim() && pendingAttachments.value.length === 0
}

/** 发送按钮文案：提前告诉用户这句话会被路由到哪个能力 */
const sendLabel = computed(() => {
  if (mediaMode.value === 'ASR') return loading.value ? '转写中…' : '开始转写'
  if (loading.value) return '处理中…'
  if (pendingAttachments.value.length) return '发送'
  return { IMAGE: '生成图片', VIDEO: '生成视频', TTS: '开始朗读' }[detectIntent(input.value)] || '发送'
})
</script>

<template>
  <section class="chat card">
    <div class="chat-head">
      <span class="ttl">{{ title }}</span>
      <span class="hint muted">回车发送 · Shift+回车换行</span>
    </div>

    <!-- 顶栏：一个模型下拉 + 转写入口；其余按输入内容自动路由 -->
    <div class="model-bar">
      <button class="model-picker" type="button" @click="modelMenuOpen = !modelMenuOpen">
        <span class="mp-label">模型</span>
        <span class="mp-name">{{ currentModelLabel }}</span>
        <span class="mp-caret">▾</span>
      </button>
      <button
        class="asr-btn"
        type="button"
        :class="{ active: mediaMode === 'ASR' }"
        @click="mediaMode = mediaMode === 'ASR' ? 'AUTO' : 'ASR'"
      >🎙 转写音频</button>
      <span class="mp-hint muted">说「画…」「生成视频…」「朗读…」会自动调用对应模型</span>

      <div v-if="modelMenuOpen" class="menu-mask" @click="modelMenuOpen = false"></div>
      <div v-if="modelMenuOpen" class="model-menu">
        <div v-for="grp in modelGroups" :key="grp.type" class="mg">
          <div class="mg-title"><span class="cap-chip" :class="grp.key">{{ grp.label }}</span></div>
          <div v-if="!grp.items.length" class="mg-empty">还没添加，去「设置 → AI 模型」添加</div>
          <button
            v-for="m in grp.items"
            :key="m.id"
            type="button"
            class="mg-item"
            :class="{ active: m.isActive }"
            @click="selectModel(m)"
          >
            <span class="mg-name">{{ m.name }}</span>
            <span class="mg-sub">{{ m.model || m.provider || '' }}<template v-if="m.isActive"> · 默认</template></span>
          </button>
        </div>
        <div class="mg-foot">
          <a href="#/settings" @click="modelMenuOpen = false">去设置添加 / 管理模型 →</a>
        </div>
      </div>
    </div>

    <div class="chat-list" ref="listEl">
      <div v-if="!messages.length" class="empty muted">
        在下方输入，让大模型帮你规划{{ mode === 'WORK' ? '今天/明天的安排' : '这一餐吃什么' }}。<br/>
        直接说「画一只猫」「生成一段视频」「朗读这段话」，会自动调用对应模型；<br/>
        还没配某类模型时，去「设置 → AI 模型」加一个就行。默认用顶部下拉选中的模型。
      </div>
      <div
        v-for="m in messages"
        :key="m.id"
        class="bubble"
        :class="m.role"
      >
        <div v-if="m.attachments && m.attachments.length" class="msg-attachments">
          <div v-for="(a, ai) in m.attachments" :key="ai" class="msg-att">
            <img v-if="a.kind === 'IMAGE' && a.preview" :src="a.preview" :alt="a.name" class="msg-att-img" />
            <span class="msg-att-name">{{ a.kind === 'IMAGE' ? '🖼' : a.kind === 'AUDIO' ? '🎤' : '📎' }} {{ a.name }}</span>
          </div>
        </div>
        <div class="bubble-text">
          <template v-for="(part, pi) in contentParts(m)" :key="pi">
            <template v-if="part.type === 'cite'">
              <button
                type="button"
                class="cite-ref"
                :class="{ active: m.activeSource === part.n }"
                :title="m.sources[part.n - 1].kbName + ' · 相似度 ' + m.sources[part.n - 1].score.toFixed(2)"
                @click="openSource(m, part.n)"
              >[{{ part.n }}]</button>
            </template>
            <template v-else>{{ part.text }}</template>
          </template><span v-if="m.streaming" class="cursor">▌</span>
          <span v-if="m.loading" class="spinner"></span>
          <span v-if="m.degraded" class="badge">降级</span>
          <span v-if="m.stopped" class="badge">已中止</span>
        </div>

        <!-- 错误单独展示：不写入助手正文 -->
        <div v-if="m.error" class="bubble-error">⚠️ {{ m.error }}</div>

        <!-- 来源：引用角标 / 来源面板 -->
        <div v-if="m.role === 'assistant' && m.sources && m.sources.length" class="sources">
          <button type="button" class="sources-toggle" @click="m.showSources = !m.showSources">
            📚 引用来源 {{ m.sources.length }} 条 {{ m.showSources ? '▲' : '▼' }}
          </button>
          <div v-if="m.showSources" class="source-list">
            <div
              v-for="(s, si) in m.sources"
              :key="(s.chunkId || si) + '-' + si"
              class="source-item"
              :class="{ active: m.activeSource === si + 1 }"
              @click="m.activeSource = si + 1"
            >
              <div class="source-head">
                <span class="source-no">[{{ si + 1 }}]</span>
                <span class="source-name">{{ s.kbName }}</span>
                <span class="source-score">相似度 {{ s.score.toFixed(2) }}</span>
              </div>
              <div class="source-text">{{ s.content }}</div>
            </div>
          </div>
        </div>

        <!-- 富内容：图片 -->
        <div v-if="m.rich && m.rich.kind === 'IMAGE'" class="rich-block">
          <div v-if="m.rich.payload && m.rich.payload.items && m.rich.payload.items.length" class="rich-grid">
            <a
              v-for="(it, j) in m.rich.payload.items"
              :key="it.url || it.b64Data || ('img-' + m.id + '-' + j)"
              :href="imageSrc(it)"
              target="_blank"
              rel="noreferrer"
              class="rich-img"
            >
              <img :src="imageSrc(it)" :alt="it.revisedPrompt || '生成的图片'" />
            </a>
          </div>
          <div v-else-if="m.rich.payload && m.rich.payload.status === 'pending'" class="muted" style="font-size:12px">
            ⏳ 图片仍在异步处理中（task_id 已提交），稍后可在相同聊天中重试获取。
          </div>
        </div>

        <!-- 富内容：TTS 音频 -->
        <div v-if="m.rich && m.rich.kind === 'AUDIO_TTS' && m.rich.payload" class="rich-media">
          <audio v-if="m.audioUrl" :src="m.audioUrl" controls preload="metadata"></audio>
          <div v-else class="muted" style="font-size: 12px;">（当前浏览器无法播放该音频）</div>
        </div>

        <!-- 富内容：视频 -->
        <div v-if="m.rich && m.rich.kind === 'VIDEO' && m.rich.payload && m.rich.payload.items" class="rich-media">
          <video
            v-for="(it, j) in m.rich.payload.items"
            :key="it.url || ('video-' + m.id + '-' + j)"
            :src="videoSrc(it)"
            controls
            preload="metadata"
            class="rich-video"
          ></video>
          <div v-if="!m.rich.payload.items.length && m.rich.payload.status === 'pending'" class="muted" style="font-size:12px">
            ⏳ 视频仍在处理中，稍后可在相同聊天中重试获取。
          </div>
        </div>
      </div>
    </div>

    <!-- 拆单结果卡片 -->
    <div v-if="parsedTasks.length" class="parsed">
      <div class="parsed-head">
        <span>拆出 {{ parsedTasks.length }} 条任务</span>
        <button class="save" @click="saveParsed" :disabled="saving">
          {{ saving ? '写入中…' : '全部写入流程表' }}
        </button>
      </div>
      <div class="parsed-list">
        <!-- 拆单结果由 parseTasks 返回，后端不带稳定 id；用「标题+分组+序号」组合成 key，
             序号只是防重复标题冲突，不作为主标识。索引 i 仍用于 removeParsed(i)。 -->
        <div v-for="(t, i) in parsedTasks" :key="`${t.group}-${t.title}-${i}`" class="parsed-item">
          <span class="p-group" :class="t.group">{{ t.group === 'TODAY' ? '今' : '明' }}</span>
          <span class="p-title">{{ t.title }}</span>
          <button class="p-rm" @click="removeParsed(i)" title="移除">✕</button>
        </div>
      </div>
    </div>

    <!-- ASR 文件选择辅助（隐藏） -->
    <input type="file" ref="fileInputRef" accept="audio/*,.mp3,.wav,.m4a,.webm,.ogg,.flac" style="display:none" @change="onFilePicked" />
    <!-- 聊天附件辅助（隐藏） -->
    <input type="file" ref="attachFileInputRef" accept=".txt,.md,.markdown,.csv,.json,.yaml,.yml,.log,.xml,.html,.htm,.js,.ts,.vue,.java,.py,.sql,.css" multiple style="display:none" @change="onAttachFilePicked" />
    <input type="file" ref="attachImageInputRef" accept="image/png,image/jpeg,image/webp,image/gif" multiple style="display:none" @change="onImagePicked" />
    <input type="file" ref="attachAudioInputRef" accept="audio/*,.mp3,.wav,.m4a,.webm,.ogg,.flac,.aac" style="display:none" @change="onAttachAudioPicked" />

    <div class="attach-bar">
      <button type="button" class="attach-btn" :disabled="loading" title="发送文件（文本类）" @click="pickAttach('FILE')">📎 文件</button>
      <button type="button" class="attach-btn" :disabled="loading" title="发送图片（需要支持视觉的文本模型）" @click="pickAttach('IMAGE')">🖼 图片</button>
      <button type="button" class="attach-btn" :disabled="loading" title="发送语音（先经语音模型转写）" @click="pickAttach('AUDIO')">🎤 语音</button>
      <span class="attach-hint muted">支持 txt/md/json 等文本、图片、语音</span>
    </div>
    <div v-if="pendingAttachments.length" class="pending-list">
      <div v-for="(a, i) in pendingAttachments" :key="i" class="pending-item">
        <img v-if="a.kind === 'IMAGE' && a.preview" :src="a.preview" :alt="a.name" class="pending-thumb" />
        <span class="pending-name">{{ a.kind === 'IMAGE' ? '🖼' : a.kind === 'AUDIO' ? '🎤' : '📎' }} {{ a.name }}</span>
        <button type="button" class="pending-rm" title="移除" @click="removePendingAttachment(i)">✕</button>
      </div>
    </div>

    <div class="chat-input">
      <!-- ASR Tab：文件选择按钮 + 已选文件名 -->
      <template v-if="mediaMode === 'ASR'">
        <div class="asr-picker" @click="openFilePicker">
          <span v-if="asrFileName" class="asr-file">{{ asrFileName }}</span>
          <span v-else class="asr-ph muted">点击选择音频文件（支持 mp3/wav/m4a/flac）</span>
        </div>
      </template>
      <textarea
        v-else
        v-model="input"
        :placeholder="mediaMode === 'ASR' ? '（先选择一个音频文件）' : placeholder"
        rows="2"
        @keydown="onKey"
        :disabled="loading"
      ></textarea>
      <div class="actions">
        <button
          v-if="mode === 'WORK' && mediaMode === 'AUTO'"
          class="parse"
          @click="parseCurrent"
          :disabled="parsing || !input.trim() || loading"
          title="把当前输入拆成任务"
        >
          {{ parsing ? '拆解中…' : '拆单' }}
        </button>
        <button v-if="loading" class="stop" @click="stop">中止</button>
        <button class="send" @click="onMainBtnClick" :disabled="sendDisabled()">{{ sendLabel }}</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.chat {
  display: flex;
  flex-direction: column;
  height: 100%;
  overflow: hidden;
  background: #FFFFFF;
  border: none;
  box-shadow: none;
  border-radius: 0;
}
.chat-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 20px;
  border-bottom: 1px solid var(--border);
  max-width: 780px;
  width: 100%;
  margin: 0 auto;
}
.ttl { font-weight: 600; font-size: 15px; color: var(--text); }
.hint { font-size: 12px; }

.attach-bar {
  display: flex; align-items: center; gap: 8px;
  padding: 6px 20px; max-width: 780px; width: 100%; margin: 0 auto;
  flex-shrink: 0;
}
.attach-btn {
  border: 1px solid var(--border-strong); background: #fff; color: var(--text);
  border-radius: 8px; padding: 4px 10px; font-size: 12.5px; cursor: pointer;
}
.attach-btn:hover:not(:disabled) { border-color: var(--brand); color: var(--brand); }
.attach-btn:disabled { opacity: .5; cursor: not-allowed; }
.attach-hint { font-size: 11.5px; }
.pending-list {
  display: flex; flex-wrap: wrap; gap: 6px;
  padding: 0 20px 6px; max-width: 780px; width: 100%; margin: 0 auto;
  flex-shrink: 0;
}
.pending-item {
  display: inline-flex; align-items: center; gap: 6px;
  border: 1px solid var(--border); border-radius: 8px; padding: 3px 6px; font-size: 12px;
  background: #F8FAFC;
}
.pending-thumb { width: 28px; height: 28px; object-fit: cover; border-radius: 4px; }
.pending-name { max-width: 180px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pending-rm { border: none; background: transparent; cursor: pointer; color: var(--muted); }
.msg-attachments { display: flex; flex-wrap: wrap; gap: 4px; margin-bottom: 6px; }
.msg-att {
  display: inline-flex; align-items: center; gap: 4px;
  background: rgba(51,112,255,.08); border-radius: 6px; padding: 2px 6px; font-size: 11.5px;
}
.msg-att-img { width: 32px; height: 32px; object-fit: cover; border-radius: 4px; }
.msg-att-name { max-width: 140px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

/* 模型栏：一个下拉 + 转写入口，其余按内容自动路由 */
.model-bar {
  position: relative;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 20px;
  border-bottom: 1px solid var(--border);
  background: #FFFFFF;
  flex-shrink: 0;
  max-width: 780px;
  width: 100%;
  margin: 0 auto;
}
.model-picker {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 7px 12px;
  font-size: 12.5px;
  border: 1px solid var(--border-strong);
  border-radius: 8px;
  background: #FFFFFF;
  color: var(--text);
  cursor: pointer;
  white-space: nowrap;
  transition: all 0.15s ease;
}
.model-picker:hover { border-color: var(--brand); color: var(--brand); }
.mp-label { color: var(--text-muted); }
.mp-name { font-weight: 600; max-width: 180px; overflow: hidden; text-overflow: ellipsis; }
.mp-caret { color: var(--text-muted); font-size: 11px; }
.asr-btn {
  padding: 7px 12px; font-size: 12.5px; border: 1px solid var(--border-strong);
  border-radius: 8px; background: #FFFFFF; color: var(--text-muted);
  cursor: pointer; white-space: nowrap; transition: all 0.15s ease;
}
.asr-btn:hover { border-color: var(--brand); color: var(--brand); }
.asr-btn.active { background: var(--brand); border-color: var(--brand); color: var(--brand-on); }
.mp-hint { font-size: 12px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.menu-mask { position: fixed; inset: 0; z-index: 20; background: transparent; }
.model-menu {
  position: absolute; left: 20px; top: 52px; z-index: 21;
  width: 330px; max-height: 420px; overflow-y: auto;
  background: #FFFFFF; border: 1px solid var(--border); border-radius: 12px;
  box-shadow: var(--shadow-float); padding: 10px 12px;
}
.mg { padding: 6px 0; border-bottom: 1px dashed var(--divider); }
.mg:last-of-type { border-bottom: none; }
.mg-title { margin-bottom: 6px; }
.mg-empty { font-size: 12px; color: var(--text-muted); padding: 2px 0; }
.mg-item {
  display: flex; flex-direction: column; align-items: flex-start; gap: 2px;
  width: 100%; text-align: left; padding: 7px 9px; margin-bottom: 4px;
  border: 1px solid transparent; border-radius: 8px; background: transparent; cursor: pointer;
}
.mg-item:hover { background: var(--surface-2); border-color: var(--border); }
.mg-item.active { background: var(--brand-soft); border-color: var(--brand); }
.mg-name { font-size: 13px; font-weight: 600; color: var(--text); }
.mg-sub { font-size: 11.5px; color: var(--text-muted); }
.mg-foot { padding: 8px 2px 2px; font-size: 12px; }
.mg-foot a { color: var(--brand); }

.cap-chip {
  display: inline-block; padding: 1px 8px; border-radius: 999px; font-size: 11px;
  color: var(--text); background: #F3F4F6; border: 1px solid var(--border);
}
.cap-chip.cap-text { background: var(--brand-soft); border-color: #C5D7FF; color: var(--brand); }
.cap-chip.cap-image { background: #FFF3E8; border-color: #FBD9BC; color: #b45309; }
.cap-chip.cap-audio { background: #F1EEFF; border-color: #DCD3FB; color: #6d28d9; }
.cap-chip.cap-video { background: #FEEEF0; border-color: #F9CCD3; color: #be123c; }
.cap-chip.cap-embedding { background: #ECFAF2; border-color: #C7EED8; color: #15803d; }

.chat-list {
  flex: 1;
  overflow-y: auto;
  padding: 20px 20px 12px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  width: 100%;
  max-width: 780px;
  margin: 0 auto;
}
.empty { text-align: center; padding: 56px 0; font-size: 13px; line-height: 1.9; }
.bubble {
  max-width: 84%;
  padding: 10px 14px;
  border-radius: 12px;
  font-size: 14px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-word;
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.bubble.user {
  align-self: flex-end;
  background: var(--brand-soft);
  border: 1px solid transparent;
  color: var(--text);
  border-radius: 12px 12px 4px 12px;
  padding: 10px 14px;
}
.bubble.assistant {
  align-self: flex-start;
  background: transparent;
  border: none;
  padding: 4px 0;
  max-width: 100%;
  width: 100%;
  color: var(--text);
}
.bubble-text { display: inline; }
.cursor {
  display: inline-block;
  margin-left: 1px;
  color: var(--text);
  animation: blink 1s steps(2, start) infinite;
}
@keyframes blink { to { visibility: hidden; } }
.spinner {
  display: inline-block;
  width: 10px;
  height: 10px;
  margin-left: 6px;
  border: 1.5px solid var(--border);
  border-top-color: var(--text);
  border-radius: 50%;
  animation: spin 0.8s linear infinite;
  vertical-align: middle;
}
@keyframes spin { to { transform: rotate(360deg); } }
.badge {
  display: inline-block;
  margin-left: 8px;
  font-size: 11px;
  color: var(--text-muted);
  border: 1px solid var(--border);
  border-radius: var(--radius-full);
  padding: 0 6px;
}
.cite-ref {
  display: inline-block;
  padding: 0 4px;
  margin: 0 1px;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--brand);
  background: var(--brand-soft);
  border: 1px solid #C5D7FF;
  border-radius: 6px;
  cursor: pointer;
  vertical-align: baseline;
}
.cite-ref:hover, .cite-ref.active { background: var(--brand-soft-2); border-color: var(--brand); }
.bubble-error {
  font-size: 12.5px;
  color: var(--danger-text);
  background: var(--danger-soft);
  border: 1px solid #FECDCA;
  border-radius: 8px;
  padding: 6px 10px;
  white-space: pre-wrap;
}
.sources { font-size: 12px; }
.sources-toggle {
  font-size: 12px;
  color: var(--text-muted);
  background: transparent;
  border: none;
  padding: 0;
  cursor: pointer;
}
.sources-toggle:hover { color: var(--text); }
.source-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 6px;
  max-height: 240px;
  overflow-y: auto;
}
.source-item {
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 7px 9px;
  background: var(--surface-2);
  cursor: pointer;
  transition: border-color 0.12s, background 0.12s;
}
.source-item:hover { border-color: #C5D7FF; }
.source-item.active { border-color: var(--brand); background: var(--brand-soft); }
.source-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: var(--text-muted);
  margin-bottom: 3px;
}
.source-no { color: var(--brand); font-weight: 600; }
.source-name { color: var(--text); font-weight: 500; }
.source-score { margin-left: auto; }
.source-text {
  color: var(--text);
  white-space: pre-wrap;
  word-break: break-word;
  line-height: 1.55;
}

/* 富内容网格/媒体 */
.rich-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(160px, 1fr));
  gap: 6px;
}
.rich-img {
  display: block;
  border-radius: 8px;
  overflow: hidden;
  border: 1px solid var(--border);
  background: #fafafa;
}
.rich-img img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
}
.rich-media { width: 100%; }
.rich-media audio { width: 100%; min-width: 260px; max-width: 100%; }
.rich-video {
  width: 100%;
  max-width: 480px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: #000;
}

.parsed {
  border-top: 1px solid var(--border);
  background: #FFFFFF;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.parsed-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13px;
  color: var(--text-muted);
}
.parsed-head .save {
  font-size: 12px;
  background: var(--brand);
  color: var(--brand-on);
  border: 1px solid var(--brand);
  padding: 4px 12px;
  border-radius: 6px;
}
.parsed-head .save:hover:not(:disabled) { background: var(--brand-hover); border-color: var(--brand-hover); color: var(--brand-on); }
.parsed-list { display: flex; flex-direction: column; gap: 6px; }
.parsed-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  background: #FFFFFF;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  font-size: 13px;
}
.p-group {
  width: 22px; height: 22px;
  display: inline-flex; align-items: center; justify-content: center;
  border-radius: var(--radius-full);
  font-size: 11px; font-weight: 600;
  background: var(--brand-soft);
  color: var(--brand);
  border: 1px solid #C5D7FF;
  flex-shrink: 0;
}
.p-group.TOMORROW { border-style: dashed; }
.p-title { flex: 1; min-width: 0; word-break: break-word; }
.p-rm {
  font-size: 11px; padding: 2px 8px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  color: var(--text-muted);
}
.p-rm:hover { border-color: var(--text); color: var(--text); }

/* 参考 FastGPT ChatInput：白卡片 + 柔和投影 + 16px 圆角
   max-width 780px 居中与气泡对齐；外层用 margin 做底边距 */
.chat-input {
  display: flex;
  gap: 8px;
  padding: 10px 12px;
  margin: 4px auto 16px;
  width: calc(100% - 32px);
  max-width: 748px;
  border: 1px solid var(--border);
  border-radius: 16px;
  background: #FFFFFF;
  box-shadow: 0px 5px 16px -4px rgba(19, 51, 107, 0.08);
  flex-shrink: 0;
  align-items: flex-end;
}
.chat-input:focus-within {
  border-color: #C5D7FF;
  box-shadow: 0px 5px 16px -4px rgba(19, 51, 107, 0.08), var(--focus-ring);
}
.chat-input textarea {
  resize: none;
  min-height: 44px;
  width: 100%;
  border: none;
  box-shadow: none !important;
  background: transparent;
  padding: 6px 4px;
  line-height: 1.6;
  font-size: 14px;
}
.chat-input textarea:focus { border: none; box-shadow: none; }
.asr-picker {
  flex: 1;
  border: 1px dashed var(--border-strong);
  border-radius: 10px;
  padding: 12px 14px;
  min-height: 44px;
  display: flex;
  align-items: center;
  cursor: pointer;
  font-size: 13px;
}
.asr-picker:hover { border-color: var(--brand); color: var(--brand); }
.asr-file { color: var(--text); }
.asr-ph { color: var(--text-muted); }

.actions { display: flex; gap: 6px; align-items: center; flex-shrink: 0; }
.parse {
  font-size: 12px;
  background: #FFFFFF;
  color: var(--text-muted);
  border: 1px solid var(--border-strong);
  padding: 6px 12px;
  white-space: nowrap;
  border-radius: 8px;
}
.parse:hover:not(:disabled) { border-color: var(--brand); color: var(--brand); background: var(--brand-soft); }
.stop {
  font-size: 12px;
  background: #FFFFFF;
  color: var(--danger-text);
  border: 1px solid #FECDCA;
  padding: 6px 12px;
  white-space: nowrap;
  border-radius: 8px;
}
.stop:hover { background: var(--danger-soft); border-color: var(--danger); color: var(--danger-text); }
.send {
  background: var(--brand);
  color: var(--brand-on);
  border: 1px solid var(--brand);
  padding: 7px 18px;
  white-space: nowrap;
  border-radius: 8px;
  font-weight: 500;
  box-shadow: var(--shadow);
}
.send:hover:not(:disabled) { background: var(--brand-hover); border-color: var(--brand-hover); color: var(--brand-on); }
.send:disabled { opacity: 0.5; cursor: not-allowed; }
</style>
