<script setup>
import { ref, reactive, computed, onMounted, onBeforeUnmount } from 'vue'
import ChatPanel from '../components/ChatPanel.vue'
import FlowTable from '../components/FlowTable.vue'
import {
  listWorkspaces, createWorkspace, renameWorkspace, deleteWorkspace,
  createConversation, renameConversation, archiveConversation, deleteConversation,
  branchConversation, listAutomations, createAutomation, updateAutomation, deleteAutomation
} from '../api'

// 流程表实例引用：用于 ChatPanel 写入任务后联动刷新
const flowRef = ref(null)

const workspaces = ref([])
const activeWorkspaceId = ref(null)
const activeConversationId = ref(null)
const loadingWs = ref(false)
const wsError = ref('')

const newWsOpen = ref(false)
const newWsName = ref('')
const editingWsId = ref(null)
const editingWsName = ref('')
const editingConvId = ref(null)
const editingConvTitle = ref('')

// 侧栏交互：搜索、折叠、行内菜单（⋯）
const searchOpen = ref(false)
const searchQuery = ref('')
const collapsedWs = ref({})
const wsMenuId = ref(null)
const convMenuId = ref(null)

const filteredWorkspaces = computed(() => {
  const q = searchQuery.value.trim().toLowerCase()
  if (!q) return workspaces.value
  const out = []
  for (const ws of workspaces.value) {
    const nameMatch = (ws.name || '').toLowerCase().includes(q)
    const convs = (ws.conversations || []).filter(
      (c) => nameMatch || (c.title || '').toLowerCase().includes(q)
    )
    if (nameMatch || convs.length) {
      out.push({ ...ws, conversations: nameMatch ? (ws.conversations || []) : convs })
    }
  }
  return out
})

// 自动化
const showAutomations = ref(false)
const automations = ref([])
const autoError = ref('')
const autoEditingId = ref(null)
const autoForm = reactive({ name: '', prompt: '', runTime: '09:00', enabled: true })

let pollTimer = null

function onTasksCreated() {
  if (flowRef.value && flowRef.value.load) {
    flowRef.value.load()
  }
}

const activeWorkspace = computed(() =>
  workspaces.value.find((w) => w.id === activeWorkspaceId.value) || null
)
const activeConversation = computed(() => {
  const ws = activeWorkspace.value
  if (!ws || !ws.conversations) return null
  return ws.conversations.find((c) => c.id === activeConversationId.value) || null
})

async function loadWorkspaces() {
  if (loadingWs.value) return
  loadingWs.value = true
  wsError.value = ''
  try {
    let list = await listWorkspaces()
    if (!Array.isArray(list)) list = []
    if (!list.length) {
      // 首次使用：自动建一个默认工作区和新对话，避免空白无法输入
      try {
        const ws = await createWorkspace('默认工作区')
        await createConversation(ws.id, '新对话')
        list = await listWorkspaces()
      } catch (e) {
        wsError.value = e.message || '初始化工作区失败'
      }
    }
    workspaces.value = list
    // 校正当前选中的工作区与会话
    if (!list.find((w) => w.id === activeWorkspaceId.value)) {
      activeWorkspaceId.value = list.length ? list[0].id : null
    }
    const ws = list.find((w) => w.id === activeWorkspaceId.value)
    if (ws) {
      const convs = ws.conversations || []
      if (!convs.find((c) => c.id === activeConversationId.value)) {
        activeConversationId.value = convs.length ? convs[0].id : null
      }
    } else {
      activeConversationId.value = null
    }
  } catch (e) {
    wsError.value = e.message || '加载工作区失败'
  } finally {
    loadingWs.value = false
  }
}

function selectConversation(wsId, convId) {
  activeWorkspaceId.value = wsId
  activeConversationId.value = convId
  closeMenus()
}

function selectWorkspace(ws) {
  activeWorkspaceId.value = ws.id
  const convs = ws.conversations || []
  activeConversationId.value = convs.length ? convs[0].id : null
  closeMenus()
}

function toggleSearch() {
  searchOpen.value = !searchOpen.value
  if (!searchOpen.value) searchQuery.value = ''
}

function toggleCollapsed(wsId) {
  collapsedWs.value = { ...collapsedWs.value, [wsId]: !collapsedWs.value[wsId] }
}

function toggleWsMenu(wsId) {
  wsMenuId.value = wsMenuId.value === wsId ? null : wsId
  convMenuId.value = null
}

function toggleConvMenu(convId) {
  convMenuId.value = convMenuId.value === convId ? null : convId
  wsMenuId.value = null
}

function closeMenus() {
  wsMenuId.value = null
  convMenuId.value = null
}

async function openNewWs() {
  newWsOpen.value = true
  newWsName.value = ''
}

async function confirmNewWs() {
  const name = newWsName.value.trim()
  if (!name) { wsError.value = '请输入工作区名称'; return }
  try {
    const ws = await createWorkspace(name)
    newWsOpen.value = false
    newWsName.value = ''
    await loadWorkspaces()
    activeWorkspaceId.value = ws.id
    const conv = await createConversation(ws.id, '新对话')
    await loadWorkspaces()
    activeConversationId.value = conv.id
  } catch (e) {
    wsError.value = e.message || '新建工作区失败'
  }
}

function startRenameWs(ws) {
  closeMenus()
  editingWsId.value = ws.id
  editingWsName.value = ws.name
}
async function confirmRenameWs() {
  const id = editingWsId.value
  if (!id) return
  const name = editingWsName.value.trim()
  if (!name) { editingWsId.value = null; return }
  try {
    await renameWorkspace(id, name)
    editingWsId.value = null
  } catch (e) {
    wsError.value = e.message || '重命名工作区失败'
  }
}

async function removeWs(ws) {
  closeMenus()
  if (!confirm(`确定删除工作区「${ws.name}」吗？里面的所有对话和消息也会被删除。`)) return
  try {
    await deleteWorkspace(ws.id)
    if (activeWorkspaceId.value === ws.id) {
      activeWorkspaceId.value = null
      activeConversationId.value = null
    }
    await loadWorkspaces()
  } catch (e) {
    wsError.value = e.message || '删除工作区失败'
  }
}

async function newConversation(wsId) {
  closeMenus()
  try {
    const c = await createConversation(wsId, '新对话')
    await loadWorkspaces()
    activeWorkspaceId.value = wsId
    activeConversationId.value = c.id
  } catch (e) {
    wsError.value = e.message || '新建对话失败'
  }
}

function startRenameConv(conv) {
  closeMenus()
  editingConvId.value = conv.id
  editingConvTitle.value = conv.title || ''
}
async function confirmRenameConv() {
  const id = editingConvId.value
  if (!id) return
  const title = editingConvTitle.value.trim()
  if (!title) { editingConvId.value = null; return }
  try {
    await renameConversation(id, title)
    editingConvId.value = null
    await loadWorkspaces()
  } catch (e) {
    wsError.value = e.message || '重命名对话失败'
  }
}

async function toggleArchive(conv) {
  closeMenus()
  try {
    await archiveConversation(conv.id, !conv.archived)
    await loadWorkspaces()
  } catch (e) {
    wsError.value = e.message || '归档操作失败'
  }
}

async function removeConversation(conv) {
  closeMenus()
  if (!confirm(`确定删除对话「${conv.title}」吗？`)) return
  try {
    await deleteConversation(conv.id)
    if (activeConversationId.value === conv.id) activeConversationId.value = null
    await loadWorkspaces()
  } catch (e) {
    wsError.value = e.message || '删除对话失败'
  }
}

async function branch(conv) {
  closeMenus()
  if (conv.archived) {
    wsError.value = '已归档的对话不能直接分支，请先取消归档'
    return
  }
  try {
    const target = await branchConversation(conv.id)
    await loadWorkspaces()
    activeWorkspaceId.value = target.workspaceId
    activeConversationId.value = target.id
  } catch (e) {
    wsError.value = e.message || '分支对话失败'
  }
}

// ---------- 自动化 ----------
async function loadAutomations() {
  autoError.value = ''
  try {
    const list = await listAutomations()
    automations.value = Array.isArray(list) ? list : []
  } catch (e) {
    autoError.value = e.message || '加载自动化失败'
  }
}

function openAutomations() {
  showAutomations.value = true
  autoEditingId.value = null
  autoForm.name = ''
  autoForm.prompt = ''
  autoForm.runTime = '09:00'
  autoForm.enabled = true
  loadAutomations()
}

async function submitAutomation() {
  autoError.value = ''
  const name = autoForm.name.trim()
  const prompt = autoForm.prompt.trim()
  const runTime = (autoForm.runTime || '').trim()
  if (!name) { autoError.value = '请填写自动化名称'; return }
  if (!prompt) { autoError.value = '请填写要自动发送的内容'; return }
  if (!/^([01]\d|2[0-3]):[0-5]\d$/.test(runTime)) { autoError.value = '时间格式应为 HH:mm（例 09:30）'; return }
  try {
    const body = { name, prompt, runTime, enabled: !!autoForm.enabled }
    if (autoEditingId.value) {
      await updateAutomation(autoEditingId.value, body)
    } else {
      await createAutomation(body)
    }
    autoEditingId.value = null
    autoForm.name = ''
    autoForm.prompt = ''
    autoForm.runTime = '09:00'
    autoForm.enabled = true
    await loadAutomations()
  } catch (e) {
    autoError.value = e.message || '保存自动化失败'
  }
}

function editAutomation(a) {
  autoEditingId.value = a.id
  autoForm.name = a.name || ''
  autoForm.prompt = a.prompt || ''
  autoForm.runTime = a.runTime || '09:00'
  autoForm.enabled = !!a.enabled
}

async function toggleAutomation(a) {
  try {
    await updateAutomation(a.id, {
      name: a.name, prompt: a.prompt, runTime: a.runTime, enabled: !a.enabled
    })
    await loadAutomations()
  } catch (e) {
    autoError.value = e.message || '更新自动化失败'
  }
}

async function removeAutomation(a) {
  if (!confirm(`确定删除自动化「${a.name}」吗？`)) return
  try {
    await deleteAutomation(a.id)
    if (autoEditingId.value === a.id) autoEditingId.value = null
    await loadAutomations()
  } catch (e) {
    autoError.value = e.message || '删除自动化失败'
  }
}

function closeAutomations() {
  showAutomations.value = false
}

function onConversationUpdated() {
  loadWorkspaces()
}

onMounted(async () => {
  document.addEventListener('click', closeMenus)
  await loadWorkspaces()
  // 定时刷新工作区：自动化触发后会在「自动化」工作区出现新对话
  pollTimer = setInterval(() => {
    if (!loadingWs.value) loadWorkspaces()
  }, 30000)
})

onBeforeUnmount(() => {
  document.removeEventListener('click', closeMenus)
  if (pollTimer) clearInterval(pollTimer)
  pollTimer = null
})
</script>

<template>
  <div class="work">
    <!-- 左侧栏：自动化 + 工作区 / 对话树 -->
    <aside class="ws-side">
      <button type="button" class="auto-entry" @click="openAutomations">
        <span>自动化</span>
      </button>

      <div class="ws-head">
        <span class="ws-title">工作区</span>
        <span class="ws-head-actions">
          <button type="button" class="icon-btn" title="搜索" @click.stop="toggleSearch">
            <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round">
              <circle cx="11" cy="11" r="7" />
              <line x1="16.5" y1="16.5" x2="21" y2="21" />
            </svg>
          </button>
          <button type="button" class="icon-btn" title="添加工作区" @click.stop="openNewWs">
            <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
              <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" />
              <line x1="12" y1="11" x2="12" y2="16" />
              <line x1="9.5" y1="13.5" x2="14.5" y2="13.5" />
            </svg>
          </button>
        </span>
      </div>

      <div v-if="searchOpen" class="ws-search">
        <input
          v-model="searchQuery"
          class="ws-input"
          placeholder="搜索工作区或对话"
          @click.stop
        />
      </div>

      <div v-if="newWsOpen" class="ws-new" @click.stop>
        <input
          v-model="newWsName"
          class="ws-input"
          placeholder="工作区名称（≤100字）"
          maxlength="100"
          @keydown.enter="confirmNewWs"
          @keydown.esc="newWsOpen = false"
        />
        <div class="ws-new-actions">
          <button type="button" class="mini primary" @click="confirmNewWs">确定</button>
          <button type="button" class="mini" @click="newWsOpen = false">取消</button>
        </div>
      </div>

      <div v-if="wsError" class="ws-error">{{ wsError }}</div>

      <div class="ws-list">
        <div v-if="!filteredWorkspaces.length && !loadingWs" class="ws-empty">还没有工作区</div>
        <div v-for="ws in filteredWorkspaces" :key="ws.id" class="ws-group">
          <div class="ws-row" :class="{ active: ws.id === activeWorkspaceId }">
            <template v-if="editingWsId === ws.id">
              <input
                v-model="editingWsName"
                class="ws-input"
                maxlength="100"
                @click.stop
                @keydown.enter="confirmRenameWs"
                @keydown.esc="editingWsId = null"
                @blur="confirmRenameWs"
              />
            </template>
            <template v-else>
              <button type="button" class="ws-caret-btn" :title="collapsedWs[ws.id] ? '展开' : '折叠'" @click.stop="toggleCollapsed(ws.id)">
                <svg viewBox="0 0 24 24" width="12" height="12" fill="currentColor">
                  <path v-if="!collapsedWs[ws.id] && !searchQuery.trim()" d="M7 10l5 5 5-5z" />
                  <path v-else d="M10 7l5 5-5 5z" />
                </svg>
              </button>
              <button type="button" class="ws-name" :title="ws.name" @click.stop="selectWorkspace(ws)">
                {{ ws.name }}
              </button>
              <button type="button" class="row-more" title="更多" @click.stop="toggleWsMenu(ws.id)">⋯</button>
              <button type="button" class="row-plus" title="新建对话" @click.stop="newConversation(ws.id)">＋</button>
              <div v-if="wsMenuId === ws.id" class="row-menu" @click.stop>
                <button type="button" @click="startRenameWs(ws)">重命名</button>
                <button type="button" class="danger" @click="removeWs(ws)">删除工作区</button>
              </div>
            </template>
          </div>

          <div v-show="!collapsedWs[ws.id] || searchQuery.trim()" class="conv-list">
            <div
              v-for="c in (ws.conversations || [])"
              :key="c.id"
              class="conv-row"
              :class="{ active: c.id === activeConversationId, archived: c.archived }"
              @click.stop="selectConversation(ws.id, c.id)"
            >
              <template v-if="editingConvId === c.id">
                <input
                  v-model="editingConvTitle"
                  class="conv-input"
                  maxlength="200"
                  @click.stop
                  @keydown.enter="confirmRenameConv"
                  @keydown.esc="editingConvId = null"
                  @blur="confirmRenameConv"
                />
              </template>
              <template v-else>
                <span class="conv-title" :title="c.title">{{ c.title }}<span v-if="c.archived" class="archived-tag">已归档</span></span>
                <button type="button" class="row-more" title="更多" @click.stop="toggleConvMenu(c.id)">⋯</button>
                <div v-if="convMenuId === c.id" class="row-menu" @click.stop>
                  <button type="button" @click="startRenameConv(c)">重命名</button>
                  <button type="button" @click="toggleArchive(c)">{{ c.archived ? '取消归档' : '归档' }}</button>
                  <button type="button" :disabled="c.archived" @click="branch(c)">分支</button>
                  <button type="button" class="danger" @click="removeConversation(c)">删除</button>
                </div>
              </template>
            </div>
          </div>
        </div>
      </div>
    </aside>

    <ChatPanel
      mode="WORK"
      :title="activeConversation ? activeConversation.title : '办公对话'"
      placeholder="规划今天/明天的安排，或让大模型帮你起草…"
      :conversation-id="activeConversationId"
      @tasks-created="onTasksCreated"
      @conversation-updated="onConversationUpdated"
    />
    <FlowTable ref="flowRef" />

    <!-- 自动化弹窗 -->
    <div v-if="showAutomations" class="auto-mask" @click.self="closeAutomations">
      <div class="auto-modal">
        <div class="auto-modal-head">
          <span class="ttl">自动化</span>
          <button type="button" class="mini" @click="closeAutomations">关闭</button>
        </div>
        <p class="auto-desc muted">每天到点自动在「自动化」工作区新建一个对话并发送这里填写的内容（需要文本模型已配置）。</p>

        <div class="auto-form">
          <input v-model="autoForm.name" class="ai" maxlength="100" placeholder="名称（≤100字，如：每日待办提醒）" />
          <textarea v-model="autoForm.prompt" class="ai auto-prompt" maxlength="2000" rows="3" placeholder="到点要发送给大模型的内容（≤2000字）"></textarea>
          <div class="auto-form-row">
            <label>时间 <input v-model="autoForm.runTime" class="ai auto-time" type="time" step="60" /></label>
            <label class="auto-check"><input v-model="autoForm.enabled" type="checkbox" /> 启用</label>
            <button type="button" class="mini primary" @click="submitAutomation">{{ autoEditingId ? '保存修改' : '新建自动化' }}</button>
            <button v-if="autoEditingId" type="button" class="mini" @click="autoEditingId = null; autoForm.name=''; autoForm.prompt=''; autoForm.runTime='09:00'; autoForm.enabled=true">取消编辑</button>
          </div>
        </div>
        <div v-if="autoError" class="ws-error">{{ autoError }}</div>

        <div class="auto-list">
          <div v-if="!automations.length" class="ws-empty">还没有自动化</div>
          <div v-for="a in automations" :key="a.id" class="auto-item">
            <div class="auto-item-main">
              <div class="auto-name">{{ a.name }} <span class="auto-time-tag">{{ a.runTime }}</span> <span v-if="!a.enabled" class="auto-off">已停用</span></div>
              <div class="auto-prompt muted">{{ a.prompt }}</div>
              <div class="auto-last muted" v-if="a.lastFiredOn">上次触发：{{ a.lastFiredOn }}</div>
            </div>
            <div class="auto-item-actions">
              <button type="button" class="mini" @click="toggleAutomation(a)">{{ a.enabled ? '停用' : '启用' }}</button>
              <button type="button" class="mini" @click="editAutomation(a)">编辑</button>
              <button type="button" class="mini danger" @click="removeAutomation(a)">删除</button>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.work {
  display: grid;
  grid-template-columns: 250px 1fr 340px;
  gap: 0;
  height: 100%;
  position: relative;
}
.work > .ws-side {
  border-right: 1px solid var(--border);
  background: #F8FAFC;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.work > :nth-child(2) {
  border-right: 1px solid var(--border);
  min-width: 0;
}
.ws-side { padding: 12px 10px; gap: 10px; }
.auto-entry {
  display: flex; align-items: center; gap: 8px;
  border: 1px solid var(--border); background: #fff; border-radius: 10px;
  padding: 10px 12px; font-size: 13.5px; font-weight: 600; color: var(--text); cursor: pointer;
}
.auto-entry:hover { border-color: var(--brand); color: var(--brand); }
.ws-head { display: flex; align-items: center; justify-content: space-between; padding: 2px 4px; }
.ws-title { font-size: 12.5px; font-weight: 600; color: var(--muted); }
.ws-head-actions { display: inline-flex; align-items: center; gap: 2px; }
.icon-btn {
  display: inline-flex; align-items: center; justify-content: center;
  width: 26px; height: 26px; border: none; background: transparent; border-radius: 6px;
  cursor: pointer; color: var(--muted);
}
.icon-btn:hover { background: #E2E8F0; color: var(--text); }
.ws-search { padding: 0 2px; }
.ws-new { display: flex; flex-direction: column; gap: 6px; }
.ws-input, .conv-input {
  width: 100%; box-sizing: border-box; border: 1px solid var(--brand); border-radius: 6px;
  padding: 5px 8px; font-size: 13px; outline: none;
}
.ws-new-actions { display: flex; gap: 6px; justify-content: flex-end; }
.ws-error {
  color: #D93025; font-size: 12px; background: #FEF2F2; border: 1px solid #FECACA;
  border-radius: 6px; padding: 5px 8px; word-break: break-all;
}
.ws-list { flex: 1; overflow-y: auto; display: flex; flex-direction: column; gap: 8px; min-height: 0; }
.ws-empty { color: var(--muted); font-size: 12.5px; padding: 10px 4px; }
.ws-group { display: flex; flex-direction: column; gap: 2px; }
.ws-row {
  position: relative; display: flex; align-items: center; gap: 2px; border-radius: 8px;
  padding: 4px 4px 4px 2px;
}
.ws-row.active { background: #EDF2FF; }
.ws-caret-btn {
  display: inline-flex; align-items: center; justify-content: center;
  width: 18px; height: 22px; border: none; background: transparent; cursor: pointer;
  color: var(--muted); padding: 0; flex-shrink: 0;
}
.ws-caret-btn:hover { color: var(--text); }
.ws-name {
  flex: 1; min-width: 0; text-align: left; border: none; background: transparent; cursor: pointer;
  font-size: 13.5px; font-weight: 600; color: var(--text);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
  padding: 2px 0;
}
.row-more, .row-plus {
  display: inline-flex; align-items: center; justify-content: center;
  width: 22px; height: 22px; flex-shrink: 0;
  border: none; background: transparent; border-radius: 5px;
  cursor: pointer; color: var(--muted); font-size: 14px; line-height: 1; padding: 0;
  opacity: 0;
}
.ws-row:hover .row-more, .ws-row:hover .row-plus,
.ws-row.active .row-more, .ws-row.active .row-plus,
.conv-row:hover .row-more, .conv-row.active .row-more { opacity: 1; }
.row-more:hover, .row-plus:hover { background: #E2E8F0; color: var(--text); }
.row-menu {
  position: absolute; right: 4px; top: calc(100% + 2px); z-index: 30;
  min-width: 120px; display: flex; flex-direction: column;
  background: #fff; border: 1px solid var(--border); border-radius: 8px;
  box-shadow: 0 8px 24px rgba(15, 23, 42, .16); padding: 4px;
}
.row-menu button {
  border: none; background: transparent; text-align: left; cursor: pointer;
  padding: 6px 10px; border-radius: 5px; font-size: 12.5px; color: var(--text); white-space: nowrap;
}
.row-menu button:hover { background: #F1F5F9; }
.row-menu button.danger { color: #D93025; }
.row-menu button:disabled { color: #CBD5E1; cursor: not-allowed; }
.conv-list { display: flex; flex-direction: column; gap: 1px; padding-left: 14px; }
.conv-row {
  position: relative; display: flex; align-items: center; gap: 2px; border-radius: 6px;
  padding: 5px 4px 5px 8px; cursor: pointer; font-size: 12.5px; color: var(--text);
}
.conv-row:hover { background: #EEF2F7; }
.conv-row.active { background: #E0EAFF; color: var(--brand); font-weight: 600; }
.conv-row.archived { color: var(--muted); }
.conv-title { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.archived-tag {
  margin-left: 4px; font-size: 11px; color: var(--muted); font-weight: 400;
}
.conv-input { font-size: 12.5px; padding: 3px 5px; }

.mini {
  border: 1px solid var(--border-strong); background: #fff; color: var(--text);
  border-radius: 6px; padding: 3px 8px; font-size: 12px; cursor: pointer;
}
.mini.primary { background: var(--brand); border-color: var(--brand); color: #fff; }
.mini.danger { color: #D93025; border-color: #FECACA; }
.mini:hover { opacity: .9; }

.auto-mask {
  position: fixed; inset: 0; background: rgba(15, 23, 42, .35);
  display: flex; align-items: center; justify-content: center; z-index: 100;
}
.auto-modal {
  width: 560px; max-width: 92vw; max-height: 82vh; overflow-y: auto;
  background: #fff; border-radius: 12px; padding: 18px 20px;
  box-shadow: 0 20px 50px rgba(15, 23, 42, .25);
}
.auto-modal-head { display: flex; align-items: center; justify-content: space-between; }
.ttl { font-weight: 600; font-size: 16px; }
.auto-desc { font-size: 12.5px; margin: 8px 0 12px; }
.auto-form { display: flex; flex-direction: column; gap: 8px; }
.ai {
  width: 100%; box-sizing: border-box; border: 1px solid var(--border-strong); border-radius: 8px;
  padding: 7px 10px; font-size: 13px; outline: none; font-family: inherit;
}
.ai:focus { border-color: var(--brand); }
.auto-prompt { resize: vertical; }
.auto-form-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; font-size: 13px; }
.auto-time { width: 110px; }
.auto-time::-webkit-calendar-picker-indicator { display: none; }
.auto-check { display: inline-flex; align-items: center; gap: 4px; white-space: nowrap; }
.auto-list { margin-top: 14px; display: flex; flex-direction: column; gap: 8px; }
.auto-item {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 10px;
  border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px;
}
.auto-item-main { flex: 1; min-width: 0; }
.auto-name { font-size: 13.5px; font-weight: 600; }
.auto-time-tag {
  display: inline-block; margin-left: 6px; font-size: 12px; font-weight: 500;
  color: var(--brand); background: #EDF2FF; border-radius: 6px; padding: 1px 6px;
}
.auto-prompt { font-size: 12.5px; margin-top: 4px; white-space: pre-wrap; word-break: break-word; }
.auto-off { font-size: 11.5px; font-weight: 500; color: var(--muted); margin-left: 4px; }
.auto-last { font-size: 11.5px; margin-top: 4px; }
.auto-item-actions { display: flex; gap: 4px; flex-shrink: 0; }

@media (max-width: 1100px) {
  .work { grid-template-columns: 220px 1fr 300px; }
}
@media (max-width: 960px) {
  .work {
    grid-template-columns: 1fr;
    grid-template-rows: auto 1fr auto;
  }
  .work > .ws-side { border-right: none; border-bottom: 1px solid var(--border); max-height: 220px; }
  .work > :nth-child(2) { border-right: none; border-bottom: 1px solid var(--border); }
}
</style>
