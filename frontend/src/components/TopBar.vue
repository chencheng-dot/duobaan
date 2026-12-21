<script setup>
import { ref, onMounted, onBeforeUnmount, computed } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { getWeather } from '../api'

const router = useRouter()
const route = useRoute()

// ========== 时间 ==========
const nowTime = ref(new Date())
let timer = null
onMounted(() => {
  timer = setInterval(() => (nowTime.value = new Date()), 1000)
})
onBeforeUnmount(() => timer && clearInterval(timer))

const weekdayMap = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六']
const timeText = computed(() => {
  const d = nowTime.value
  const hh = String(d.getHours()).padStart(2, '0')
  const mm = String(d.getMinutes()).padStart(2, '0')
  const wd = weekdayMap[d.getDay()]
  const period = d.getHours() < 5 ? '凌晨' : d.getHours() < 11 ? '上午'
    : d.getHours() < 13 ? '中午' : d.getHours() < 18 ? '下午' : '晚上'
  return `${hh}:${mm}  ${wd} · ${period}`
})

// ========== 天气 ==========
const weather = ref(null)
let weatherTimer = null
let weatherSeq = 0

async function loadWeather() {
  const mySeq = ++weatherSeq
  try {
    const w = await getWeather()
    if (mySeq === weatherSeq) weather.value = w
  } catch (e) {
    if (mySeq === weatherSeq) weather.value = null
  }
}
function forceRefresh() {
  // 清缓存：下次 /api/weather/now 请求直接重新取（后端 TTL 控制数据新鲜度）
  loadWeather()
}
onMounted(() => {
  loadWeather()
  // 每 60 秒刷新一次天气；用户在设置页保存后最多 60s 内自动生效
  weatherTimer = setInterval(loadWeather, 60 * 1000)
})
onBeforeUnmount(() => weatherTimer && clearInterval(weatherTimer))

const weatherReady = computed(() => {
  return weather.value && weather.value.status === 'OK'
})
const weatherIsError = computed(() => weather.value && weather.value.status === 'ERROR')
const weatherErrMsg = computed(() => weather.value?.message || '获取失败')

// 天气文字 → SVG 图标类型
const weatherIconType = computed(() => {
  if (!weatherReady.value) return weatherIsError.value ? 'error' : 'unknown'
  const t = weather.value.text
  if (/雷|暴.*雨|冰雹/.test(t)) return 'thunder'
  if (/雪/.test(t)) return 'snow'
  if (/雨/.test(t)) return 'rain'
  if (/雾|霾|沙尘/.test(t)) return 'fog'
  if (/阴/.test(t)) return 'cloudy'
  if (/多云/.test(t)) return 'partly'
  if (/晴/.test(t)) return 'sunny'
  return 'unknown'
})

const weatherText = computed(() => {
  if (weatherIsError.value) return '获取失败'
  if (!weatherReady.value) return '未配置天气'
  const parts = [weather.value.text || '晴']
  if (weather.value.temp !== undefined && weather.value.temp !== null && weather.value.temp !== '—') {
    parts.push(`${weather.value.temp}℃`)
  }
  return parts.join(' ')
})
const feelsText = computed(() => {
  if (weatherIsError.value) return weatherErrMsg.value.length > 14 ? weatherErrMsg.value.slice(0, 12) + '…' : weatherErrMsg.value
  if (!weatherReady.value) return '前往「设置」配置 Key'
  const f = weather.value.feelsLike
  if (f === undefined || f === null || f === '' || f === '—') return '体感—'
  return `体感${f}℃`
})

// ========== 路由跳转 ==========
const routes = [
  { key: 'dopamine', label: '多巴胺', to: '/dopamine' },
  { key: 'work', label: '办公', to: '/work' }
]
const activeKey = computed(() => route.name)
function go(key, to) {
  if (activeKey.value !== key) router.push(to)
}
function goSettings() { router.push('/settings') }
</script>

<template>
  <header class="topbar">
    <!-- LOGO -->
    <div class="logo" @click="() => router.push('/')">
      <svg class="logo-svg" viewBox="0 0 32 32" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
        <path d="M6 14 L16 4 L26 14 V26 H6 Z" />
        <path d="M10 26 V18 H22 V26" />
        <path d="M16 9 V26" stroke-width="1" opacity="0.5"/>
      </svg>
      <span class="logo-text">多巴胺</span>
    </div>

    <!-- 导航 -->
    <nav class="nav">
      <div
        v-for="r in routes"
        :key="r.key"
        class="nav-item"
        :class="{ active: activeKey === r.key }"
        @click="go(r.key, r.to)"
      >{{ r.label }}</div>
    </nav>

    <!-- 右侧：天气 + 时间 + 设置 -->
    <div class="right">
      <!-- 天气 -->
      <div
        class="weather-block"
        :class="{
          'is-empty': !weatherReady && !weatherIsError,
          'is-error': weatherIsError
        }"
        :title="weatherIsError ? ('错误：' + weatherErrMsg + ' · 点击查看/重试')
                : weatherReady ? (weatherText + ' · ' + feelsText + ' · 点击立即刷新')
                : '点击前往「设置」配置天气服务'"
        @click="weatherReady ? forceRefresh() : goSettings()"
      >
        <!-- sunny -->
        <svg v-if="weatherIconType === 'sunny'" class="wicon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <circle cx="12" cy="12" r="4"/>
          <path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M4.93 19.07l1.41-1.41M17.66 6.34l1.41-1.41"/>
        </svg>
        <!-- partly cloudy -->
        <svg v-else-if="weatherIconType === 'partly'" class="wicon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <circle cx="9" cy="9" r="3.2"/>
          <path d="M9 3v1.2M4.22 4.22l.84.84M3 9h1.2"/>
          <path d="M15 14a4 4 0 0 1 4 4H9a4 4 0 0 1 0.2-7.99A5.5 5.5 0 0 1 15 14z"/>
        </svg>
        <!-- cloudy -->
        <svg v-else-if="weatherIconType === 'cloudy'" class="wicon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <path d="M7 18h11a4 4 0 0 0 0.2-7.99A5.5 5.5 0 0 0 6 12.6 4 4 0 0 0 7 18z"/>
        </svg>
        <!-- rain -->
        <svg v-else-if="weatherIconType === 'rain'" class="wicon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <path d="M7 14h11a4 4 0 0 0 0.2-7.99A5.5 5.5 0 0 0 6 8.6 4 4 0 0 0 7 14z"/>
          <path d="M10 17l-1 3M14 17l-1 3M18 17l-1 3"/>
        </svg>
        <!-- snow -->
        <svg v-else-if="weatherIconType === 'snow'" class="wicon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <path d="M7 14h11a4 4 0 0 0 0.2-7.99A5.5 5.5 0 0 0 6 8.6 4 4 0 0 0 7 14z"/>
          <path d="M12 17v5M10 18l4 3M14 18l-4 3"/>
        </svg>
        <!-- thunder -->
        <svg v-else-if="weatherIconType === 'thunder'" class="wicon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <path d="M7 13h11a4 4 0 0 0 0.2-7.99A5.5 5.5 0 0 0 6 7.6 4 4 0 0 0 7 13z"/>
          <path d="M12 15l-2 4h3l-1 4 4-6h-3l1-3"/>
        </svg>
        <!-- fog -->
        <svg v-else-if="weatherIconType === 'fog'" class="wicon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <path d="M5 10h14M5 14h14M5 18h14"/>
          <circle cx="18" cy="8" r="2" stroke-width="1.3"/>
        </svg>
        <!-- error -->
        <svg v-else-if="weatherIconType === 'error'" class="wicon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <path d="M10.29 3.86L1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71-3L13.71 3.86a2 2 0 0 0-3.42 0z"/>
          <path d="M12 9v4M12 17.01v.01"/>
        </svg>
        <!-- unknown -->
        <svg v-else class="wicon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <circle cx="12" cy="12" r="9"/>
          <path d="M9.5 9a2.5 2.5 0 0 1 5 0c0 2-2.5 2.2-2.5 4"/>
          <circle cx="12" cy="18" r="0.8" fill="currentColor"/>
        </svg>

        <div class="wtext">
          <div class="wline1">{{ weatherText }}</div>
          <div class="wline2">{{ feelsText }}</div>
        </div>
      </div>

      <div class="divider"></div>

      <div class="time-block">
        <span class="time">{{ timeText }}</span>
      </div>

      <button class="settings-btn" title="设置" @click="goSettings">
        <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
          <circle cx="12" cy="12" r="3"/>
          <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/>
        </svg>
      </button>
    </div>
  </header>
</template>

<style scoped>
.topbar {
  height: var(--topbar-h);
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 20px;
  background: #FFFFFF;
  border-bottom: 1px solid var(--border);
  gap: 16px;
  flex-shrink: 0;
}
.logo {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  color: var(--brand);
}
.logo-svg { color: var(--brand); }
.logo-text {
  font-size: 16px;
  font-weight: 600;
  letter-spacing: 0.5px;
  color: var(--text);
}
.nav {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-left: 16px;
}
.nav-item {
  padding: 6px 14px;
  font-size: 13px;
  color: var(--text-muted);
  border: 1px solid transparent;
  border-radius: 8px;
  cursor: pointer;
  transition: all 0.12s;
}
.nav-item:hover { color: var(--brand); background: var(--surface-2); }
.nav-item.active {
  color: var(--brand);
  background: var(--brand-soft);
  font-weight: 600;
}
.right {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-left: auto;
}
.weather-block {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: #FFFFFF;
  cursor: pointer;
  transition: border-color 0.12s, box-shadow 0.12s, color 0.12s;
}
.weather-block:hover { border-color: var(--brand); box-shadow: var(--shadow); }
.weather-block.is-empty {
  color: var(--text-muted);
  border-style: dashed;
}
.weather-block.is-empty:hover { color: var(--brand); border-color: var(--brand); }
.weather-block.is-error {
  color: var(--danger-text);
  border-color: #FECACA;
  border-style: dashed;
}
.weather-block.is-error:hover {
  background: var(--danger-soft);
}
.wicon { color: var(--brand); }
.weather-block.is-empty .wicon { color: var(--text-faint); opacity: 0.8; }
.weather-block.is-error .wicon { color: var(--danger); }
.wtext { line-height: 1.3; }
.wline1 { font-size: 12px; font-weight: 600; color: var(--text); }
.weather-block.is-empty .wline1 { color: var(--text-muted); font-weight: 500; }
.weather-block.is-error .wline1 { color: var(--danger-text); font-weight: 600; }
.wline2 { font-size: 11px; color: var(--text-muted); }
.weather-block.is-error .wline2 { color: var(--danger-text); }
.divider { width: 1px; height: 28px; background: var(--border); }
.time-block { font-size: 13px; color: var(--text); }
.time { letter-spacing: 0.4px; }
.settings-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px; height: 34px;
  border-radius: 8px;
  background: #FFFFFF;
  border: 1px solid var(--border);
  color: var(--text-muted);
  cursor: pointer;
  transition: all 0.12s;
}
.settings-btn:hover { border-color: var(--brand); color: var(--brand); background: var(--brand-soft); }
</style>
