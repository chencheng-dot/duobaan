<script setup>
import { ref, onMounted, computed, reactive, watch } from 'vue'
import {
  getLlmConfig, saveLlmConfig, getAllProviders,
  getWeatherConfig, getModelsOverview,
  listApiProfiles, createApiProfile, updateApiProfile, activateApiProfile, deleteApiProfile
} from '../api'

// ====================== AI 能力元数据（数据驱动 → 统一列表 / 表单 / 保存）======================
// 设置页把 5 种 AI 能力放进同一个列表，每条用「能力」标签区分；天气模型单独一块。
// key 与 g 的状态键一致，type 与后端 ApiProfileType 一致。
const CAP_DEFS = [
  { key: 'text',      type: 'LLM',       label: '文本',   hint: '对话 / 拆单 / 写作',        symbol: '💬', nameHint: '如 个人对话-4o',            timeout: 30 },
  { key: 'image',     type: 'IMAGE',     label: '图片',   hint: '文生图',                    symbol: '🎨', nameHint: '如 DALL·E 3 官方',          timeout: 60 },
  { key: 'audio',     type: 'AUDIO',     label: '语音',   hint: '朗读 / 转写',               symbol: '🎵', nameHint: '如 TTS+Whisper',            timeout: 30 },
  { key: 'video',     type: 'VIDEO',     label: '视频',   hint: '文生视频',                  symbol: '🎬', nameHint: '如 Seedance 官方',          timeout: 180 },
  { key: 'embedding', type: 'EMBEDDING', label: '向量化', hint: '知识库检索',                symbol: '🧮', nameHint: '如 千问 text-embedding',    timeout: 30 }
]
// 表单当前处在哪一类能力上（添加 / 编辑共用同一套表单）
const tab = ref('text')
// 表单是否展开：默认收起，点「+ 添加模型」或「编辑」才展开
const formOpen = ref(false)
const activeTab = computed(() => CAP_DEFS.find(t => t.key === tab.value) || CAP_DEFS[0])

// providersAll = { LLM: [...], IMAGE: [...], AUDIO: [...], VIDEO: [...], WEATHER: [...] }
const providersAll = ref({})

// 每个普通 Tab（前 4 个 = 非天气）一份响应式状态
function makeGenericState({ timeoutSeconds = 30 } = {}) {
  return reactive({
    form: { name: '', providerCode: '', baseUrl: '', apiKey: '', model: '', timeoutSeconds },
    saving: false, saved: false, editingId: null, profiles: []
  })
}
const g = reactive({
  text:      makeGenericState(),
  image:     makeGenericState(),
  audio:     makeGenericState(),                            // 语音：默认 30s
  video:     makeGenericState({ timeoutSeconds: 180 }),     // 视频：默认 180s
  embedding: makeGenericState()
})
// 编辑已有配置时不允许改能力类型（改类型等于把 Key 挪到另一类，容易误配置）
const editingExisting = computed(() => !!g[tab.value]?.editingId)

// 天气独立（字段不一样：apiHost / location / cacheTtl）
const weather = reactive({
  form: { name: '', provider: 'qweather', apiHost: '', apiKey: '', location: '北京', cacheTtlSeconds: 600 },
  saving: false, saved: false, editingId: null, profiles: []
})

const loading = ref(true)
const errorMsg = ref('')
const delConfirm = ref({ open: false, type: null, id: null, name: '' })
const urlDirtyHint = reactive({}) // { text: true, image: true, ... } 失焦后已自动清洗

/**
 * 对 baseUrl / location 这种极易粘成 Markdown 行的字段做前端清洗（与后端 UrlSanitizer.java 同语义）。
 * 用户截图里实测： "> `https://dashscope.aliyuncs.com/api/v1/.../video-synthesis`platform.qq..."
 *   —— 前缀的 "` >" 导致 Java URI 抛 Illegal character in scheme name at index 0。
 */
const URL_ENVELOPE = new Set([' ', '\t', '\n', '\r', '\u00a0', '`', "'", '"', '<', '>', '(', ')', '[', ']', '{', '}', '|', '_', '*', '>', '：', ':', '·', '•'])
const ACTION_SUFFIX_RE = /\/(videos\/generations|images\/generations|audio\/speech|audio\/transcriptions|chat\/completions|completions|embeddings|models|services\/aigc\/video-generation\/video-synthesis[^/]*|services\/aigc\/multimodal-generation\/generation[^/]*|services\/aigc\/image-generation\/generation[^/]*)$/i
function sanitizeBaseUrlClient(raw) {
  if (raw == null) return raw
  let s = String(raw).replace(/\r/g, '').trim()
  if (!s) return s
  // 1. 去首尾 Markdown 包络字符（可能多层）
  let changed
  do {
    changed = false
    while (s && URL_ENVELOPE.has(s[0])) { s = s.slice(1); changed = true }
    while (s && URL_ENVELOPE.has(s[s.length - 1])) { s = s.slice(0, -1); changed = true }
  } while (changed && s)
  if (!s) return s
  // 2. 找到第一个 http/https 位置，砍掉前面垃圾
  const httpIdx = Math.min(...[s.indexOf('http://'), s.indexOf('https://')].filter(x => x >= 0))
  if (Number.isFinite(httpIdx) && httpIdx > 0) s = s.slice(httpIdx)
  // 3. 保留到「第一个非法 URL 字符」之前（中文、反引号、控制符、全角）
  const good = []
  for (let i = 0; i < s.length; i++) {
    const c = s[i], code = s.charCodeAt(i)
    if (code <= 0x20 || code > 126 || c === '`' || c === '"' || c === "'" || c === '<' || c === '>') {
      if (c === '?' || c === '#' || c === '&' || c === '=') { good.push(c); continue }
      break
    }
    good.push(c)
  }
  s = good.join('')
  // 4. 去掉尾部 action 路径（防止用户把 endpoint 塞进 baseUrl → 404），最多 3 次
  for (let i = 0; i < 3; i++) {
    const m = s.match(ACTION_SUFFIX_RE)
    if (!m || m.index + m[0].length !== s.length) break
    s = s.slice(0, m.index)
  }
  // 5. 去掉尾部多余 / 但保留 :// 之后的双斜杠
  while (s.length > 1 && s.endsWith('/')) {
    if (!s.includes('://')) break
    const schemeSep = s.indexOf('://')
    let j = s.length - 1, count = 0
    while (j >= 0 && s[j] === '/') { j--; count++ }
    if (count <= 1) break
    if (j <= schemeSep + 2) break
    s = s.slice(0, -1)
  }
  return s.trim()
}
/** baseUrl 格式校验：必须以 http:// 或 https:// 开头，且不含空白字符 */
function isValidBaseUrl(s) {
  return /^https?:\/\/[^\s]+$/i.test(String(s || '').trim())
}
/** 天气 API Host 归一化：去掉 scheme 与尾部斜杠，保持与后端 WeatherService 的契约一致（scheme 可选、允许尾斜杠） */
function normalizeApiHost(v) {
  return String(v || '').trim().replace(/^https?:\/\//i, '').replace(/\/+$/, '')
}
/** 天气 API Host 校验：去掉 scheme 与尾斜杠后再校验主机名（可带端口），不接受路径（和风 Host 形如 xxx.def.qweatherapi.com） */
function isValidApiHost(s) {
  return /^[a-z0-9][a-z0-9.-]*(:\d+)?$/i.test(normalizeApiHost(s))
}
function cleanCurrentBaseUrl(tabKey) {
  if (!tabKey || !g[tabKey]) return
  const st = g[tabKey]
  const orig = st.form.baseUrl || ''
  const cleaned = sanitizeBaseUrlClient(orig)
  if (cleaned !== orig) {
    st.form.baseUrl = cleaned
    st.saved = false
    urlDirtyHint[tabKey] = true
  }
  // model 也顺手 trim 一下
  if (st.form.model && st.form.model !== st.form.model.trim()) {
    st.form.model = st.form.model.trim()
    st.saved = false
  }
}
function cleanWeatherHost() {
  const orig = weather.form.apiHost || ''
  const cleaned = sanitizeBaseUrlClient(orig)
  if (cleaned !== orig) {
    weather.form.apiHost = cleaned
    weather.saved = false
  }
}

// 提供给模板：当前"普通 Tab"状态（如果当前是天气 Tab 则为 null）
const currentGeneric = computed(() => {
  if (tab.value === 'weather') return null
  return g[tab.value]
})
const currentType = computed(() => activeTab.value?.type)
const currentProviders = computed(() => providersAll.value[currentType.value] || [])

// 统一列表：5 类 AI 能力平铺，卡片带能力标签（天气不在此列表，单独一块）
const allAiProfiles = computed(() => CAP_DEFS.flatMap(c =>
  (g[c.key].profiles || []).map(p => ({ ...p, capKey: c.key, capLabel: c.label, capHint: c.hint }))
))

// ====================== 添加 / 编辑 / 取消 ======================
/** 点「+ 添加模型」：展开表单并把能力切到指定项（默认文本） */
function startAdd(key = 'text') {
  const cap = CAP_DEFS.find(c => c.key === key) || CAP_DEFS[0]
  // 清掉所有类型的编辑态，避免多个 Tab 同时残留 editingId 造成保存串类型
  CAP_DEFS.forEach(c => { g[c.key].editingId = null })
  tab.value = cap.key
  const s = g[cap.key]
  s.form.name = ''
  s.form.apiKey = ''
  s.form.timeoutSeconds = cap.timeout
  applyPresetTo(cap.key, (providersAll.value[cap.type] || [])[0]?.code || '', true)
  formOpen.value = true
  s.saved = false
}
/** 点卡片上的「编辑」：按该条配置的真实类型打开表单 */
function editProfileCard(p) {
  const cap = CAP_DEFS.find(c => c.type === p.profileType) || CAP_DEFS[0]
  tab.value = cap.key
  g[cap.key].editingId = p.id
  const s = g[cap.key]
  s.form.name = p.name || ''
  s.form.providerCode = p.provider || ''
  s.form.baseUrl = p.baseUrl || ''
  s.form.apiKey = ''
  s.form.model = p.model || ''
  s.form.timeoutSeconds = p.timeoutSeconds || cap.timeout
  formOpen.value = true
  s.saved = false
}
/** 切换能力类型：编辑已有配置时禁止（避免把 Key 写到错误类型下） */
function switchCap(key) {
  if (editingExisting.value || key === tab.value) return
  const cap = CAP_DEFS.find(c => c.key === key)
  if (!cap) return
  tab.value = key
  const s = g[key]
  s.form.name = ''
  s.form.apiKey = ''
  s.form.timeoutSeconds = cap.timeout
  applyPresetTo(key, (providersAll.value[cap.type] || [])[0]?.code || '', true)
}
function cancelForm() {
  g[tab.value].editingId = null
  formOpen.value = false
}
function capLabelOf(type) {
  const c = CAP_DEFS.find(x => x.type === type)
  return c ? c.label : String(type || '')
}

// 正在编辑的配置「已保存的 Key（打码版）」，只用于给用户看当前生效的是哪把 Key。
// 输入框始终保持为空 = 不修改，绝不把打码值塞进输入框（塞了就会被当真 Key 提交）。
const editingMaskedKey = computed(() => {
  const s = currentGeneric.value
  if (!s || !s.editingId) return ''
  const p = s.profiles.find(q => q.id === s.editingId)
  return p ? (p.apiKeyMasked || '') : ''
})
const weatherEditingMaskedKey = computed(() => {
  if (!weather.editingId) return ''
  const p = weather.profiles.find(q => q.id === weather.editingId)
  return p ? (p.apiKeyMasked || '') : ''
})

/** 与后端 ApiProfileService.isMaskedKey 同一判定：打码串不允许当真 Key 提交 */
function looksMasked(k) {
  if (!k) return false
  const v = String(k).trim()
  if (!v) return false
  return v.includes('****') || /^\*+$/.test(v)
}

// ====================== 初始化加载 ======================
async function loadAll() {
  try {
    loading.value = true
    // 并行：拉所有 providersAll + 6 种 profiles + 旧 config（回填到天气/文本）
    const [allProv, llmCfgOld, wthCfgOld,
      textList, imgList, audList, vidList, embList, wthList] = await Promise.all([
        getAllProviders(),
        getLlmConfig().catch(() => null),
        getWeatherConfig().catch(() => null),
        listApiProfiles('LLM').catch(() => []),
        listApiProfiles('IMAGE').catch(() => []),
        listApiProfiles('AUDIO').catch(() => []),
        listApiProfiles('VIDEO').catch(() => []),
        listApiProfiles('EMBEDDING').catch(() => []),
        listApiProfiles('WEATHER').catch(() => [])
      ])
    providersAll.value = allProv || {}

    // ---- 文本默认 ----
    const textProv = (providersAll.value.LLM || [])[0]?.code || 'CHATGPT'
    Object.assign(g.text.form, {
      providerCode: llmCfgOld?.provider || textProv,
      baseUrl: llmCfgOld?.baseUrl || '',
      model: llmCfgOld?.model || '',
      timeoutSeconds: llmCfgOld?.timeoutSeconds || 30
    })
    if (!g.text.form.baseUrl) applyPresetTo('text', textProv, /*silent*/true)
    g.text.profiles = textList
    applyActiveTo('text', textList)

    // ---- 图片默认 ----
    g.image.form.timeoutSeconds = 60
    applyPresetTo('image', (providersAll.value.IMAGE || [])[0]?.code, true)
    g.image.profiles = imgList
    applyActiveTo('image', imgList)

    // ---- 语音默认 ----
    g.audio.form.timeoutSeconds = 30
    applyPresetTo('audio', (providersAll.value.AUDIO || [])[0]?.code, true)
    g.audio.profiles = audList
    applyActiveTo('audio', audList)

    // ---- 视频默认 ----
    g.video.form.timeoutSeconds = 180
    applyPresetTo('video', (providersAll.value.VIDEO || [])[0]?.code, true)
    g.video.profiles = vidList
    applyActiveTo('video', vidList)

    // ---- 向量化默认 ----
    g.embedding.form.timeoutSeconds = 30
    applyPresetTo('embedding', (providersAll.value.EMBEDDING || [])[0]?.code, true)
    g.embedding.profiles = embList
    applyActiveTo('embedding', embList)

    // ---- 天气 ----
    if (wthCfgOld) {
      Object.assign(weather.form, {
        provider: wthCfgOld.provider || 'qweather',
        apiHost: wthCfgOld.apiHost || '',
        location: wthCfgOld.location || '北京',
        cacheTtlSeconds: wthCfgOld.cacheTtlSeconds || 600
      })
    }
    weather.profiles = wthList
    applyActiveWeather(wthList)
  } catch (e) {
    errorMsg.value = '加载配置失败：' + e.message
  } finally {
    loading.value = false
  }
}

function applyActiveTo(key, list) {
  const p = list.find(q => q.isActive)
  if (!p) return
  const s = g[key]
  s.editingId = null
  s.form.name = p.name || ''
  s.form.providerCode = p.provider || ''
  s.form.baseUrl = p.baseUrl || ''
  s.form.apiKey = ''  // 打码，不给明文
  s.form.model = p.model || ''
  s.form.timeoutSeconds = p.timeoutSeconds || 30
}
function applyActiveWeather(list) {
  const p = list.find(q => q.isActive)
  if (!p) return
  weather.editingId = null
  weather.form.name = p.name || ''
  weather.form.provider = p.provider || 'qweather'
  weather.form.apiHost = p.baseUrl || ''
  weather.form.apiKey = ''
  weather.form.location = p.location || '北京'
  weather.form.cacheTtlSeconds = p.cacheTtlSeconds || 600
}

function applyPresetTo(key, code, silent = false) {
  const type = CAP_DEFS.find(t => t.key === key)?.type
  const presets = providersAll.value[type] || []
  const preset = presets.find(p => p.code === code)
  const s = g[key]
  s.form.providerCode = code
  if (preset?.baseUrl) s.form.baseUrl = preset.baseUrl
  if (preset?.defaultModel) s.form.model = preset.defaultModel
  if (!silent) s.saved = false
}

// ====================== 通用保存/激活/删除（前 4 个 Tab）======================
async function saveGeneric() {
  const type = currentType.value, s = currentGeneric.value
  try {
    s.saving = true; s.saved = false
    // 格式校验：原先该输入框完全不校验，用户可存入任意脏串（后端 sanitize 后仍可能是非法 URL）
    if (s.form.baseUrl && !isValidBaseUrl(s.form.baseUrl)) {
      throw new Error('API Base URL 格式不正确：必须以 http:// 或 https:// 开头且不含空格，例如 https://api.openai.com/v1')
    }
    const name = (s.form.name || '').trim() || `未命名-${activeTab.value.label}`
    const payload = {
      profileType: type,
      name,
      provider: s.form.providerCode,
      baseUrl: s.form.baseUrl || '',
      model: s.form.model || '',
      apiKey: s.form.apiKey || '',
      location: null, cacheTtlSeconds: null,
      timeoutSeconds: s.form.timeoutSeconds,
      setActive: true
    }
    let created
    if (s.editingId) {
      created = await updateApiProfile(s.editingId, payload)
    } else {
      if (!payload.apiKey) throw new Error('新建配置请填写 API Key（编辑模式下留空可保留原 Key）')
      created = await createApiProfile(payload)
    }
    s.form.name = created.name
    // 保存成功后清空输入框：绝不要把打码值(abcd****wxyz)回填到表单，
    // 否则下一次点「保存」会把打码串当真 Key 提交，真实 Key 被覆盖后所有调用都 401
    s.form.apiKey = ''
    s.profiles = await listApiProfiles(type)
    const reloaded = s.profiles.find(q => q.id === created.id)
    if (reloaded) s.editingId = reloaded.id
    s.saved = true
    setTimeout(() => { s.saved = false }, 2500)
  } catch (e) {
    errorMsg.value = '保存失败：' + e.message
  } finally {
    s.saving = false
  }
}

/** 设为某能力在聊天页的默认模型（同一能力只会有一条 isActive=true） */
async function activateGeneric(key, id) {
  const type = CAP_DEFS.find(t => t.key === key)?.type
  if (!type) { errorMsg.value = '激活失败：未知的模型类型'; return }
  try {
    await activateApiProfile(id)
    g[key].profiles = await listApiProfiles(type)
    g[key].saved = true
    setTimeout(() => { g[key].saved = false }, 1800)
  } catch (e) { errorMsg.value = '激活失败：' + e.message }
}

// ====================== 天气保存/激活/编辑 ======================
async function saveWeather() {
  try {
    weather.saving = true; weather.saved = false
    // 格式校验 + 归一化：先去掉 https:// 前缀与尾部斜杠，再校验主机名；保存时提交归一化后的值（后端会自行补 https://）
    const apiHost = normalizeApiHost(weather.form.apiHost)
    if (apiHost && !isValidApiHost(apiHost)) {
      throw new Error('天气 API Host 格式不正确：只填主机名，可带 https:// 前缀，不要带路径，例如 abc123xyz.def.qweatherapi.com')
    }
    const payload = {
      profileType: 'WEATHER',
      name: (weather.form.name || '').trim() || '未命名天气',
      provider: weather.form.provider || 'qweather',
      baseUrl: apiHost,
      model: null,
      apiKey: weather.form.apiKey || '',
      location: weather.form.location || '北京',
      cacheTtlSeconds: weather.form.cacheTtlSeconds || 600,
      timeoutSeconds: null,
      setActive: true
    }
    let created
    if (weather.editingId) {
      created = await updateApiProfile(weather.editingId, payload)
    } else {
      if (!payload.apiKey) throw new Error('新建天气配置请填写 API Key（编辑模式下留空可保留原 Key）')
      created = await createApiProfile(payload)
    }
    weather.form.name = created.name
    // 同 saveGeneric：打码值一律不回填，避免二次保存把打码串写进库
    weather.form.apiKey = ''
    weather.form.apiHost = apiHost   // 表单回显归一化后的值，与库中一致
    weather.profiles = await listApiProfiles('WEATHER')
    const reloaded = weather.profiles.find(q => q.id === created.id)
    if (reloaded) weather.editingId = reloaded.id
    try { window.dispatchEvent(new CustomEvent('weather:forceRefresh')) } catch (_) {}
    weather.saved = true
    setTimeout(() => { weather.saved = false }, 2500)
  } catch (e) {
    errorMsg.value = '保存失败：' + e.message
  } finally {
    weather.saving = false
  }
}
async function activateWeather(id) {
  try {
    await activateApiProfile(id)
    weather.profiles = await listApiProfiles('WEATHER')
    const p = weather.profiles.find(q => q.id === id)
    if (p) {
      weather.editingId = p.id
      weather.form.name = p.name || ''
      weather.form.provider = p.provider || 'qweather'
      weather.form.apiHost = p.baseUrl || ''
      weather.form.location = p.location || '北京'
      weather.form.cacheTtlSeconds = p.cacheTtlSeconds || 600
    }
    try { window.dispatchEvent(new CustomEvent('weather:forceRefresh')) } catch (_) {}
    weather.saved = true
    setTimeout(() => { weather.saved = false }, 1800)
  } catch (e) { errorMsg.value = '激活失败：' + e.message }
}
function editWeatherProfile(p) {
  weather.editingId = p.id
  weather.form.name = p.name || ''
  weather.form.provider = p.provider || 'qweather'
  weather.form.apiHost = p.baseUrl || ''
  weather.form.location = p.location || '北京'
  weather.form.cacheTtlSeconds = p.cacheTtlSeconds || 600
  weather.form.apiKey = ''
}

// ====================== 删除（前 4 通用 + 天气 合并）======================
function askDelete(scope, p) {
  delConfirm.value = { open: true, type: scope, id: p.id, name: p.name }
}
function cancelDelete() { delConfirm.value = { open: false, type: null, id: null, name: '' } }
async function confirmDelete() {
  const { type, id } = delConfirm.value
  if (!id) return
  try {
    await deleteApiProfile(id)
    if (type !== 'weather') {
      const def = CAP_DEFS.find(t => t.key === type)
      g[type].profiles = await listApiProfiles(def.type)
      if (g[type].editingId === id) {
        g[type].editingId = null
        g[type].form.name = ''
      }
    } else {
      weather.profiles = await listApiProfiles('WEATHER')
      if (weather.editingId === id) {
        weather.editingId = null
        weather.form.name = ''
      }
    }
    cancelDelete()
  } catch (e) {
    errorMsg.value = '删除失败：' + e.message
  }
}

watch(errorMsg, (v) => { if (v) setTimeout(() => { errorMsg.value = '' }, 5000) })

onMounted(loadAll)
</script>

<template>
  <div class="settings">
    <section class="title-row">
      <div class="title-text">
        <h1>系统设置</h1>
      </div>
      <div class="title-line"></div>
    </section>

    <!-- ============ AI 模型接口：一个统一列表，每条卡片标注能力 ============ -->
    <section class="section-head" v-if="!loading">
      <div class="section-text">
        <h2 class="section-title">AI 模型接口</h2>
        <p class="section-sub">
          添加过的模型都会出现在这里，也会出现在聊天页顶部的模型下拉里。
          聊天时按你的话自动调用对应能力；某种能力还没添加时，助手会直接提醒你去补。
        </p>
      </div>
      <button class="add-model-btn" @click="startAdd()">＋ 添加模型</button>
    </section>

    <section class="info-card" v-if="!loading">
      <div v-if="!allAiProfiles.length" class="empty-models">
        还没有添加任何 AI 模型。点右上角「＋ 添加模型」，先选能力（文本 / 图片 / 语音 / 视频 / 向量化），
        再填 Base URL、API Key 和模型 ID 就能用了。
      </div>
      <div class="profile-list" v-else>
        <div
          v-for="p in allAiProfiles"
          :key="p.id"
          class="profile-card"
          :class="{ active: p.isActive }"
        >
          <div class="profile-head">
            <div class="profile-name">
              <span class="cap-chip" :class="'cap-' + p.capKey">{{ p.capLabel }}</span>
              <span class="pname">{{ p.name }}</span>
              <span v-if="p.isActive" class="badge badge-active">聊天页默认</span>
            </div>
            <div class="profile-actions">
              <button v-if="!p.isActive" class="mini-btn" @click="activateGeneric(p.capKey, p.id)">设为默认</button>
              <button class="mini-btn" @click="editProfileCard(p)">编辑</button>
              <button class="mini-btn danger" @click="askDelete(p.capKey, p)">删除</button>
            </div>
          </div>
          <div class="profile-body">
            <div class="profile-meta"><span class="k">提供商</span><span class="v">{{ p.provider || '—' }}</span></div>
            <div class="profile-meta"><span class="k">模型</span><span class="v mono">{{ p.model || '—' }}</span></div>
            <div class="profile-meta"><span class="k">Base URL</span><span class="v mono">{{ p.baseUrl || '—' }}</span></div>
            <div class="profile-meta"><span class="k">Key</span><span class="v mono muted">{{ p.apiKeyMasked }}</span></div>
          </div>
        </div>
      </div>
    </section>

    <div v-if="loading" class="loading-state">加载中…</div>

    <!-- ========================================================= -->
    <!-- 通用模态 Tab（文本 / 图片 / 语音 / 视频）结构完全一致   -->
    <!-- ========================================================= -->
    <template v-if="formOpen && currentGeneric && !loading">
      <section class="config-card">
        <div class="card-head-row">
          <h2 class="card-title">{{ editingExisting ? '编辑模型' : '添加模型' }}</h2>
          <button class="mini-btn" @click="cancelForm">取消</button>
        </div>
        <p class="card-subtitle">先选能力，再选提供商 —— 预设会自动填好 Base URL 和默认模型。</p>
        <div class="cap-row">
          <button
            v-for="c in CAP_DEFS"
            :key="c.key"
            type="button"
            class="cap-btn"
            :class="{ active: tab === c.key }"
            :disabled="editingExisting && tab !== c.key"
            @click="switchCap(c.key)"
          >
            <span class="cap-name">{{ c.symbol }} {{ c.label }}</span>
            <span class="cap-hint">{{ c.hint }}</span>
          </button>
        </div>
      </section>

      <section class="config-card">
        <h2 class="card-title">选择提供商</h2>
        <div class="provider-grid">
          <div
            v-for="p in currentProviders"
            :key="p.code"
            class="provider-card"
            :class="{ active: currentGeneric.form.providerCode === p.code }"
            @click="applyPresetTo(tab, p.code); currentGeneric.saved = false"
          >
            <div class="provider-name">{{ p.name }}</div>
            <div class="provider-url" v-if="p.baseUrl">{{ p.baseUrl.replace('https://', '') }}</div>
            <div class="provider-url muted" v-else>自定义</div>
          </div>
        </div>
      </section>

      <section class="config-card">
        <h2 class="card-title">连接配置</h2>
        <div class="config-item">
          <label class="lbl">配置名称</label>
          <input v-model="currentGeneric.form.name" :placeholder="`如 ${activeTab.nameHint}`" @input="currentGeneric.saved = false" />
        </div>
        <div class="config-item">
          <label class="lbl">API Base URL <button type="button" class="mini-btn" @click="cleanCurrentBaseUrl(tab)">🧼 一键清洗</button></label>
          <input v-model="currentGeneric.form.baseUrl" placeholder="例如 https://api.openai.com/v1 — 不要把具体 /videos/generations 粘进来"
                 @input="currentGeneric.saved = false; urlDirtyHint[tab] = false"
                 @blur="cleanCurrentBaseUrl(tab)" />
          <p class="hint" v-if="currentProviders.find(q => q.code === currentGeneric.form.providerCode)">
            预设：{{ currentProviders.find(q => q.code === currentGeneric.form.providerCode).baseUrl || '（自定义，请填写）' }}
          </p>
          <p class="hint warn" v-if="urlDirtyHint[tab]">
            ⚠️ 检测到你粘贴了 Markdown 包络字符（> ` https://…）或把具体接口路径粘进来了 — 已自动清洗为合法 baseUrl。如果清洗不对请手动改。
          </p>
        </div>
        <div class="config-item">
          <label class="lbl">API Key <span class="required">*</span></label>
          <input v-model="currentGeneric.form.apiKey" placeholder="粘贴 Key，编辑时留空表示不换 Key" @input="currentGeneric.saved = false" />
          <p class="hint" v-if="!currentGeneric.form.apiKey && editingMaskedKey">
            当前已保存：<code>{{ editingMaskedKey }}</code>（留空 = 不修改；要换 Key 就直接粘贴新的完整 Key）
          </p>
          <p class="hint warn" v-if="looksMasked(currentGeneric.form.apiKey)">
            ⚠️ 这看起来是<strong>打码后的 Key</strong>（形如 abcd****wxyz），不能作为 Key 保存。要换 Key 请粘贴完整的新 Key，否则请清空此输入框。
          </p>
          <p class="hint">Key 仅保存在本地 MySQL；设置页 list/详情接口返回的永远是打码版；删除 = 物理行清空不留残片</p>
        </div>
        <div class="config-item">
          <label class="lbl">模型 ID</label>
          <input v-model="currentGeneric.form.model"
                 :placeholder="activeTab.type==='IMAGE'?'如 dall-e-3':activeTab.type==='AUDIO'?'如 tts-1':activeTab.type==='VIDEO'?'如 seedance-1-0-pro 或 wan2.1-t2v-turbo':activeTab.type==='EMBEDDING'?'如 text-embedding-v3（千问）':'如 gpt-4o-mini'"
                 @input="currentGeneric.saved = false" @blur="cleanCurrentBaseUrl(tab)" />
          <p class="hint" v-if="currentProviders.find(q => q.code === currentGeneric.form.providerCode)?.defaultModel">
            推荐：{{ currentProviders.find(q => q.code === currentGeneric.form.providerCode).defaultModel }}
          </p>
          <p class="hint" v-if="activeTab.type === 'VIDEO'">
            🎬 万相（Dashscope）视频：本系统已强制走原生异步接口，无需把具体接口地址写进 Base URL（否则会 404）。Base URL 留 <code>https://dashscope.aliyuncs.com/compatible-mode/v1</code> 或只写 dashscope 域名，系统会自动路由。
          </p>
        </div>
        <div class="config-item">
          <label class="lbl">超时（秒）</label>
          <input v-model.number="currentGeneric.form.timeoutSeconds" type="number" min="5" max="600" @input="currentGeneric.saved = false" />
          <p class="hint">图片一般 30-60 秒；视频建议 120-300 秒；文本一般 10-30 秒</p>
        </div>
      </section>

      <div class="save-area">
        <button class="save-btn" @click="saveGeneric" :disabled="currentGeneric.saving">
          {{ currentGeneric.saving ? '保存中…' : (editingExisting ? '保存修改' : '保存并设为默认') }}
        </button>
        <button class="mini-btn" type="button" @click="cancelForm">取消</button>
        <div v-if="currentGeneric.saved" class="save-success">已保存{{ activeTab.label }}模型，并设为聊天页默认</div>
      </div>

      <section class="info-card">
        <h2 class="card-title">{{ activeTab.label }}说明</h2>
        <template v-if="tab==='text'">
          <div class="info-list">
            <div class="info-item"><strong>ChatGPT</strong> — platform.openai.com，推荐 gpt-4o / gpt-4o-mini</div>
            <div class="info-item"><strong>DeepSeek</strong> — platform.deepseek.com，便宜且强，R1 推理</div>
            <div class="info-item"><strong>豆包</strong> — console.volces.com/ark，字节火山引擎</div>
            <div class="info-item"><strong>千问</strong> — dashscope.console.aliyun.com，阿里云</div>
            <div class="info-item"><strong>自定义</strong> — 任何 OpenAI 兼容端点（/chat/completions）</div>
          </div>
        </template>
        <template v-else-if="tab==='image'">
          <div class="info-list">
            <div class="info-item"><strong>DALL·E 3 (OpenAI)</strong> — /images/generations，支持 1024×1792 横/竖</div>
            <div class="info-item"><strong>Seedream 混元生图</strong> — 火山方舟 seedream-t2i-pro 系列</div>
            <div class="info-item"><strong>万相</strong> — 阿里通义 wanx2.x 系列（走兼容式 API）</div>
            <div class="info-item"><strong>自定义</strong> — 任何 OpenAI 兼容 /images/generations 端点</div>
          </div>
        </template>
        <template v-else-if="tab==='audio'">
          <div class="info-list">
            <div class="info-item"><strong>OpenAI (TTS + Whisper)</strong> — 一套配置兼顾 TTS(/audio/speech) 与 ASR(/audio/transcriptions)。模型框填 TTS 模型（如 tts-1/tts-1-hd），ASR 后端默认自动回退 whisper-1（如果模型框填 tts 开头），也可直接写 whisper-1</div>
            <div class="info-item"><strong>火山语音 / MiniMax</strong> — 直接选预设填 Key 即可</div>
            <div class="info-item"><strong>自定义</strong> — 任何 OpenAI 兼容 /audio/speech 和 /audio/transcriptions 端点</div>
          </div>
        </template>
        <template v-else-if="tab==='video'">
          <div class="info-list">
            <div class="info-item"><strong>Seedance</strong> — 火山方舟生视频 seedance-1-0-pro 系列</div>
            <div class="info-item"><strong>可灵 Kling (快手)</strong> — api.klingai.com/v1，kling-v1</div>
            <div class="info-item"><strong>万相视频</strong> — 阿里通义 wanx2.x-v2v-turbo</div>
            <div class="info-item"><strong>自定义</strong> — 任何 OpenAI 兼容 /videos/generations 端点。多数视频厂商是异步"提交+轮询"，首版支持同步直接返回 URL，或 status=pending 时二次调用</div>
          </div>
        </template>
      </section>
    </template>

    <!-- ============ 天气模型：独立一块（不参与聊天页能力路由） ============ -->
    <section class="section-head weather-head" v-if="!loading">
      <div class="section-text">
        <h2 class="section-title">天气模型</h2>
        <p class="section-sub">和风天气：首页与聊天页的天气卡片都从这里取数，填一次就够。</p>
      </div>
    </section>

    <template v-if="!loading">
      <section class="config-card">
        <h2 class="card-title">和风天气</h2>
        <div class="config-item">
          <label class="lbl">配置名称</label>
          <input v-model="weather.form.name" placeholder="如 默认北京" @input="weather.saved = false" />
        </div>
        <div class="config-item">
          <label class="lbl">API Host <span class="required">*</span></label>
          <input v-model="weather.form.apiHost" placeholder="例如：abc123xyz.def.qweatherapi.com（可带 https:// 前缀，不要带路径）" @input="weather.saved = false" @blur="cleanWeatherHost" />
          <p class="hint">
            <strong>和风自 2026 年起停用了旧公共域名（geoapi/devapi/api.qweather.com，全部返回 404）</strong>。
            请在 <code>console.qweather.com → 设置 → API Host</code> 页面复制你的<strong>个人专属 Host</strong>（形如
            <code>xxx.def.qweatherapi.com</code>），粘贴到此。
          </p>
        </div>
        <div class="config-item">
          <label class="lbl">API Key <span class="required">*</span></label>
          <input v-model="weather.form.apiKey" placeholder="访问 console.qweather.com 控制台创建凭据后粘贴" @input="weather.saved = false" />
          <p class="hint" v-if="!weather.form.apiKey && weatherEditingMaskedKey">
            当前已保存：<code>{{ weatherEditingMaskedKey }}</code>（留空 = 不修改；要换 Key 就直接粘贴新的完整 Key）
          </p>
          <p class="hint warn" v-if="looksMasked(weather.form.apiKey)">
            ⚠️ 这看起来是<strong>打码后的 Key</strong>（形如 abcd****wxyz），不能作为 Key 保存。要换 Key 请粘贴完整的新 Key，否则请清空此输入框。
          </p>
          <p class="hint">
            创建凭据时「身份认证方式」选择 <strong>API 密钥</strong>，「选择启用的 API」选择
            <strong>指定 API</strong>，按下方清单勾选 3 个即可。
          </p>
        </div>
        <div class="config-item">
          <label class="lbl">城市名 <span class="required">*</span></label>
          <input v-model="weather.form.location" placeholder="如 北京、上海、成都、广州" @input="weather.saved = false" />
          <p class="hint">支持中文城市名，系统会自动解析为 LocationID。也可直接输入数字 LocationID（如 101010100）</p>
        </div>
        <div class="config-item">
          <label class="lbl">缓存时长（秒）</label>
          <input v-model.number="weather.form.cacheTtlSeconds" type="number" min="60" max="7200" @input="weather.saved = false" />
          <p class="hint">避免频繁调用，默认 600 秒（10 分钟）</p>
        </div>
      </section>

      <section class="config-card">
        <h2 class="card-title">需要启用的 API（3 个）</h2>
        <p class="card-subtitle">
          在「和风控制台 → 项目管理 → 凭据 → 编辑 → 指定 API」里勾选下面这 3 项
        </p>
        <div class="api-list">
          <div class="api-card">
            <div class="api-head"><span class="api-name">GeoAPI</span><span class="tag tag-free">免费</span></div>
            <div class="api-desc"><strong>用途：</strong>中文城市名 → LocationID</div>
            <div class="api-path"><strong>接口：</strong><code>geoapi.qweather.com/v2/city/lookup</code></div>
          </div>
          <div class="api-card">
            <div class="api-head"><span class="api-name">天气预报</span><span class="tag tag-free">免费</span></div>
            <div class="api-desc"><strong>用途：</strong>实时天气 + 体感</div>
            <div class="api-path"><strong>接口：</strong><code>devapi.qweather.com/v7/weather/now</code></div>
          </div>
          <div class="api-card">
            <div class="api-head"><span class="api-name">天气指数</span><span class="tag tag-free">免费</span><span class="tag tag-note">限免</span></div>
            <div class="api-desc"><strong>用途：</strong>穿衣/紫外线等生活指数</div>
            <div class="api-path"><strong>接口：</strong><code>devapi.qweather.com/v7/indices/1d</code></div>
          </div>
        </div>
      </section>

      <div class="save-area">
        <button class="save-btn" @click="saveWeather" :disabled="weather.saving">
          {{ weather.saving ? '保存中…' : '保存天气配置并启用' }}
        </button>
        <div v-if="weather.saved" class="save-success">配置已保存，下次刷新即生效</div>
      </div>

      <section class="info-card" v-if="weather.profiles.length">
        <h2 class="card-title">已保存的天气配置（{{ weather.profiles.length }}）</h2>
        <div class="profile-list">
          <div
            v-for="p in weather.profiles"
            :key="p.id"
            class="profile-card"
            :class="{ active: p.isActive, editing: weather.editingId === p.id }"
          >
            <div class="profile-head">
              <div class="profile-name">
                <span class="pname">{{ p.name }}</span>
                <span v-if="p.isActive" class="badge badge-active">使用中</span>
                <span v-if="weather.editingId === p.id" class="badge badge-edit">编辑中</span>
              </div>
              <div class="profile-actions">
                <button v-if="!p.isActive" class="mini-btn" @click="activateWeather(p.id)">设为默认</button>
                <button class="mini-btn" @click="editWeatherProfile(p)">编辑</button>
                <button class="mini-btn danger" @click="askDelete('weather', p)">删除</button>
              </div>
            </div>
            <div class="profile-body">
              <div class="profile-meta"><span class="k">API Host</span><span class="v mono">{{ p.baseUrl || '—' }}</span></div>
              <div class="profile-meta"><span class="k">Key</span><span class="v mono muted">{{ p.apiKeyMasked }}</span></div>
              <div class="profile-meta"><span class="k">城市</span><span class="v">{{ p.location || '—' }}</span></div>
              <div class="profile-meta"><span class="k">缓存</span><span class="v">{{ p.cacheTtlSeconds ? p.cacheTtlSeconds + ' 秒' : '—' }}</span></div>
              <div class="profile-meta"><span class="k">更新</span><span class="v muted">{{ p.updatedAt }}</span></div>
            </div>
          </div>
        </div>
      </section>
    </template>

    <div v-if="errorMsg" class="save-error" style="text-align:center">{{ errorMsg }}</div>

    <Teleport to="body">
      <div v-if="delConfirm.open" class="modal-mask" @click.self="cancelDelete">
        <div class="modal">
          <h3 class="modal-title">确认删除？</h3>
          <p class="modal-body">
            即将删除配置 <code>{{ delConfirm.name }}</code>。
            <br/><strong>删除后数据行将从数据库物理移除，API Key 不留残片，无法恢复。</strong>
          </p>
          <div class="modal-actions">
            <button class="btn-ghost" @click="cancelDelete">取消</button>
            <button class="btn-danger" @click="confirmDelete">确认删除</button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
.settings {
  display: flex; flex-direction: column; gap: 16px;
  max-width: 760px; margin: 0 auto;
  height: 100%; overflow-y: auto;
  padding: 24px 20px;
  background: var(--surface);
}
.title-row { display: flex; align-items: center; gap: 16px; padding-bottom: 4px; }
.title-text h1 { font-size: 20px; font-weight: 600; letter-spacing: 0.3px; }
.title-text .sub { font-size: 13px; color: var(--text-muted); margin-top: 4px; }
.title-line { flex: 1; height: 1px; background: var(--border); }

/* ===== 统一模型列表：AI 模型接口 / 天气模型 ===== */
.section-head { display: flex; align-items: flex-end; justify-content: space-between; gap: 16px; margin-top: 4px; }
.section-title { font-size: 16px; font-weight: 600; }
.section-sub { font-size: 12px; color: var(--text-muted); margin-top: 6px; line-height: 1.6; max-width: 560px; }
.weather-head { margin-top: 12px; }
.add-model-btn {
  flex-shrink: 0; padding: 9px 16px; font-size: 13px; font-weight: 500;
  border: 1px solid var(--brand); border-radius: 8px;
  background: var(--brand); color: var(--brand-on); cursor: pointer;
  transition: background 0.12s; box-shadow: var(--shadow);
}
.add-model-btn:hover { background: var(--brand-hover); border-color: var(--brand-hover); color: var(--brand-on); }
.empty-models { font-size: 13px; color: var(--text-muted); line-height: 1.8; padding: 6px 2px; }
.cap-row { display: flex; flex-wrap: wrap; gap: 8px; }
.cap-btn {
  display: flex; flex-direction: column; align-items: flex-start; gap: 2px;
  padding: 8px 12px; border: 1px solid var(--border-strong); border-radius: 8px;
  background: #FFFFFF; cursor: pointer; transition: all 0.12s; font-size: 13px; color: var(--text);
}
.cap-btn:hover:not(:disabled) { border-color: var(--brand); color: var(--brand); }
.cap-btn.active { border-color: var(--brand); background: var(--brand-soft); color: var(--brand); box-shadow: 0 0 0 2.4px rgba(51, 112, 255, 0.12); }
.cap-btn:disabled { opacity: 0.45; cursor: not-allowed; }
.cap-btn .cap-hint { font-size: 11px; color: var(--text-muted); }
.cap-chip {
  display: inline-block; padding: 1px 8px; border-radius: 999px; font-size: 11px;
  color: var(--text); background: #F3F4F6; border: 1px solid var(--border);
}
.cap-chip.cap-text { background: var(--brand-soft); border-color: #C5D7FF; color: var(--brand); }
.cap-chip.cap-image { background: #FFF3E8; border-color: #FBD9BC; color: #b45309; }
.cap-chip.cap-audio { background: #F1EEFF; border-color: #DCD3FB; color: #6d28d9; }
.cap-chip.cap-video { background: #FEEEF0; border-color: #F9CCD3; color: #be123c; }
.cap-chip.cap-embedding { background: #ECFAF2; border-color: #C7EED8; color: #15803d; }
.card-head-row { display: flex; align-items: center; justify-content: space-between; }
.card-head-row .card-title { margin-bottom: 0; }

.tabs { display: flex; flex-wrap: wrap; gap: 0; border-bottom: 1px solid var(--border); }
.tab {
  position: relative; padding: 10px 16px; font-size: 14px; font-weight: 500;
  color: var(--text-muted); cursor: pointer; transition: color 0.12s;
  margin-right: 8px; display: inline-flex; align-items: center; gap: 6px;
}
.tab-symbol { font-size: 15px; }
.tab .dot { width: 6px; height: 6px; border-radius: 50%; background: var(--success); }
.tab:hover { color: var(--brand); }
.tab.active { color: var(--brand); border-bottom: 2px solid var(--brand); margin-bottom: -1px; font-weight: 600; }

.loading-state { text-align: center; padding: 60px; color: var(--text-muted); }

.config-card {
  background: #FFFFFF; border: 1px solid var(--border);
  border-radius: var(--radius-card); padding: 20px; box-shadow: var(--shadow);
}
.card-title { font-size: 15px; font-weight: 600; margin-bottom: 16px; }

.provider-grid {
  display: grid; grid-template-columns: repeat(auto-fill, minmax(170px, 1fr)); gap: 10px;
}
.provider-card {
  padding: 14px 12px; border: 1px solid var(--border); border-radius: 8px;
  cursor: pointer; transition: all 0.12s; background: #FFFFFF;
}
.provider-card:hover { border-color: var(--brand); box-shadow: var(--shadow); }
.provider-card.active { border-color: var(--brand); background: var(--brand-soft); box-shadow: 0 0 0 2.4px rgba(51, 112, 255, 0.12); }
.provider-card.active .provider-name { color: var(--brand); }
.provider-name { font-size: 14px; font-weight: 600; margin-bottom: 4px; }
.provider-url { font-size: 11px; color: var(--text-muted); overflow: hidden; text-overflow: ellipsis; }
.provider-url.muted { font-style: italic; }

.config-item { margin-bottom: 16px; }
.config-item:last-child { margin-bottom: 0; }
.lbl { display: block; font-size: 13px; font-weight: 500; margin-bottom: 8px; }
.required { color: var(--danger); }
.hint { font-size: 12px; color: var(--text-muted); margin-top: 6px; line-height: 1.6; }
.hint.warn {
  color: #92400e;
  background: #FFF7E6;
  border: 1px solid #F7D08A;
  border-radius: 6px;
  padding: 6px 9px;
}
.hint code {
  background: #F9FAFB; border: 1px solid var(--border);
  padding: 1px 6px; border-radius: 4px; font-size: 11px;
}
.lbl .mini-btn { margin-left: 8px; }

.save-area {
  display: flex; flex-direction: column; align-items: center;
  gap: 8px; padding: 4px 0;
}
.save-btn {
  padding: 10px 36px; background: var(--brand); color: var(--brand-on);
  border: 1px solid var(--brand); border-radius: 8px;
  font-size: 14px; font-weight: 500; transition: opacity 0.12s, background 0.12s;
  box-shadow: var(--shadow);
}
.save-btn:hover:not(:disabled) { background: var(--brand-hover); border-color: var(--brand-hover); }
.save-success { font-size: 13px; color: var(--success); }
.save-error { font-size: 13px; color: var(--danger); }

.info-card {
  background: #FFFFFF; border: 1px solid var(--border);
  border-radius: var(--radius-card); padding: 20px; box-shadow: var(--shadow);
}
.info-list { display: flex; flex-direction: column; gap: 8px; }
.info-item {
  padding: 10px 12px; background: #FAFAFA;
  border: 1px solid var(--border); border-radius: var(--radius);
  font-size: 13px; line-height: 1.6; color: var(--text-muted);
}
.info-item strong { color: var(--text); font-weight: 600; }
.info-item code {
  background: #FFFFFF; border: 1px solid var(--border);
  padding: 1px 6px; border-radius: 4px; font-size: 11px;
}

.card-subtitle {
  font-size: 13px; color: var(--text-muted);
  margin-top: -8px; margin-bottom: 16px; line-height: 1.6;
}
.api-list { display: flex; flex-direction: column; gap: 10px; }
.api-card {
  padding: 14px 14px 12px; border: 1px solid var(--border);
  border-radius: var(--radius); background: #FAFAFA;
}
.api-head { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; }
.api-name { font-size: 14px; font-weight: 600; color: var(--text); }
.tag {
  display: inline-flex; align-items: center; padding: 1px 8px;
  border-radius: 10px; font-size: 11px; line-height: 1.8; border: 1px solid var(--border);
}
.tag-free { color: #1f7a3d; border-color: #cde7d4; background: #eef9f1; }
.tag-paid { color: #9a3412; border-color: #f5cfc0; background: #fef3ee; }
.tag-note { color: #78520a; border-color: #f1dfa7; background: #fff8e4; }
.api-desc { font-size: 12.5px; color: var(--text-muted); margin-bottom: 4px; line-height: 1.6; }
.api-path { font-size: 12px; color: var(--text-muted); }
.api-path code {
  background: #FFFFFF; border: 1px solid var(--border);
  padding: 1px 6px; border-radius: 4px; font-size: 11px;
}

/* ===== 多套配置列表卡片 ===== */
.profile-list { display: flex; flex-direction: column; gap: 12px; }
.profile-card {
  border: 1px solid var(--border); border-radius: 10px;
  background: var(--surface-2); padding: 14px; transition: all 0.12s;
}
.profile-card:hover { border-color: #CBD6F2; }
.profile-card.active {
  border-color: var(--brand); background: var(--brand-soft);
  box-shadow: 0 0 0 2.4px rgba(51, 112, 255, 0.12);
}
.profile-card.editing {
  border-color: var(--brand); background: var(--brand-soft);
}
.profile-head {
  display: flex; align-items: center; justify-content: space-between;
  gap: 10px; margin-bottom: 10px;
}
.profile-name { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.pname { font-size: 15px; font-weight: 600; color: var(--text); }
.badge {
  display: inline-flex; align-items: center; padding: 1px 8px;
  border-radius: 10px; font-size: 11px; line-height: 1.8; border: 1px solid var(--border);
}
.badge-active { color: var(--success-text); border-color: #ABEFC6; background: var(--success-soft); }
.badge-edit   { color: #475467;    border-color: #D0D5DD;    background: #F2F4F7; }
.profile-actions { display: flex; gap: 6px; flex-shrink: 0; }
.mini-btn {
  padding: 4px 10px; font-size: 12px; background: #FFFFFF;
  border: 1px solid var(--border-strong); border-radius: 6px;
  color: var(--text); cursor: pointer; transition: all 0.12s;
}
.mini-btn:hover { border-color: var(--brand); color: var(--brand); }
.mini-btn.danger { color: var(--danger-text); border-color: #FECDCA; background: #FFF5F0; }
.mini-btn.danger:hover { background: var(--danger-soft); border-color: var(--danger); color: var(--danger-text); }

.profile-body {
  display: grid; grid-template-columns: repeat(auto-fill, minmax(180px, 1fr));
  gap: 6px 16px;
}
.profile-meta {
  display: flex; justify-content: space-between; align-items: center;
  font-size: 12.5px; line-height: 1.8;
}
.profile-meta .k { color: var(--text-muted); flex-shrink: 0; margin-right: 8px; }
.profile-meta .v {
  color: var(--text); text-align: right;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 160px;
}
.profile-meta .v.muted { color: var(--text-muted); }
.profile-meta .v.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 11.5px;
}

/* ===== Modal ===== */
.modal-mask {
  position: fixed; inset: 0; background: rgba(17, 24, 36, 0.4);
  display: flex; align-items: center; justify-content: center; z-index: 9999;
}
.modal {
  width: 420px; max-width: 92vw; background: #FFFFFF;
  border: 1px solid var(--border); border-radius: 14px;
  padding: 22px 24px 18px; box-shadow: 0 20px 60px rgba(19, 51, 107, 0.22);
}
.modal-title { font-size: 16px; font-weight: 600; margin: 0 0 10px 0; }
.modal-body {
  font-size: 13px; color: var(--text-muted); line-height: 1.7; margin: 0 0 18px 0;
}
.modal-body code {
  background: #F9FAFB; border: 1px solid var(--border);
  padding: 1px 6px; border-radius: 4px; font-size: 11.5px; color: var(--text);
}
.modal-body strong { color: #b91c1c; }
.modal-actions { display: flex; gap: 10px; justify-content: flex-end; }
.btn-ghost {
  padding: 7px 16px; font-size: 13px; background: #FFFFFF;
  border: 1px solid var(--border); border-radius: 8px;
  color: var(--text); cursor: pointer; transition: all 0.12s;
}
.btn-ghost:hover { border-color: var(--text); }
.btn-danger {
  padding: 7px 16px; font-size: 13px; font-weight: 500;
  background: #b91c1c; border: 1px solid #b91c1c; border-radius: 8px;
  color: #FFFFFF; cursor: pointer; transition: opacity 0.12s;
}
.btn-danger:hover { opacity: 0.9; }
</style>
