<script setup lang="ts">
import { computed, ref } from 'vue'
import { REPLAY_SPEEDS, replayStart, type ReplayPlayer, type ReplayPlayerView } from './replay-player'

const props = defineProps<{ view: ReplayPlayerView; player: ReplayPlayer }>()

const manifest = computed(() => props.view.manifest)
const applied = computed(() => props.view.appliedSeq)
const playing = computed(() => props.view.status === 'playing')
const loading = computed(() => props.view.status === 'loading')
const atStart = computed(() => !manifest.value || BigInt(applied.value) <= replayStart(manifest.value))
const atEnd = computed(() => manifest.value !== null && applied.value === manifest.value.headSeq)
const empty = computed(() => manifest.value !== null && manifest.value.headSeq === '0')
const jump = ref('')
const durationText = computed(() => {
  const total = Math.floor((manifest.value?.durationMs ?? 0) / 1000)
  return `${Math.floor(total / 60)} 分 ${total % 60} 秒`
})

/** 滑块用 0..1000 的刻度，映射到可用快照起点至 headSeq，避免把大序号塞进 Number。 */
const sliderValue = computed(() => {
  const value = manifest.value
  if (!value) return 0
  const first = replayStart(value)
  const head = BigInt(value.headSeq)
  if (head <= first) return 1000
  const current = BigInt(applied.value)
  if (current <= first) return 0
  if (current >= head) return 1000
  return Number(((current - first) * 1000n) / (head - first))
})

function seqAt(position: number): string {
  const value = manifest.value
  if (!value) return '0'
  const first = replayStart(value)
  const head = BigInt(value.headSeq)
  if (head <= first) return head.toString()
  return (first + ((head - first) * BigInt(position)) / 1000n).toString()
}

async function scrub(event: Event) {
  await props.player.seek(seqAt(Number((event.target as HTMLInputElement).value)))
}

async function jumpTo() {
  await props.player.seek(jump.value.trim())
}

function onSpeed(event: Event) {
  props.player.setSpeed(Number((event.target as HTMLSelectElement).value))
}

async function toggle() {
  if (playing.value) props.player.pause()
  else await props.player.play()
}
</script>

<template>
  <section class="controls">
    <div class="row">
      <button type="button" :disabled="loading || atStart" @click="player.step(-1)">上一个</button>
      <button type="button" class="primary" :disabled="loading || empty || (!playing && atEnd)" @click="toggle">
        {{ playing ? '暂停' : '播放' }}
      </button>
      <button type="button" :disabled="loading || !manifest || atEnd" @click="player.step(1)">下一个</button>
      <label class="speed">
        倍速
        <select :value="view.speed" :disabled="!manifest" @change="onSpeed">
          <option v-for="speed in REPLAY_SPEEDS" :key="speed" :value="speed">{{ speed }}x</option>
        </select>
      </label>
    </div>
    <div class="row">
      <label for="position">位置</label>
      <input
        id="position"
        type="range"
        min="0"
        max="1000"
        step="1"
        :value="sliderValue"
        :disabled="loading || !manifest"
        @change="scrub"
      />
    </div>
    <div class="row">
      <label for="jump">定位序号</label>
      <input id="jump" v-model="jump" type="text" inputmode="numeric" placeholder="例如 1234" />
      <button type="button" :disabled="loading || !manifest" @click="jumpTo">定位</button>
    </div>
    <div v-if="manifest" class="metrics">
      <span>可回放事件 {{ manifest.firstSeq }} – {{ manifest.headSeq }}</span>
      <span>已应用 {{ applied }}</span>
      <span>时长 {{ durationText }}</span>
    </div>
    <p v-if="manifest" class="status" :data-status="view.status">当前：{{ playing ? '播放中' : loading ? '加载中…' : atEnd ? '已到末尾' : '已暂停' }}</p>
  </section>
</template>

<style scoped>
.controls { display: grid; gap: 8px; margin-bottom: 20px; padding: 16px; border: 1px solid #d8e0dc; border-radius: 12px; background: #fff; }
.row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.row label { margin: 0; font-size: 13px; color: #4a5a54; }
.row input[type='range'] { flex: 1; width: auto; padding: 0; border: 0; }
.row input[type='text'] { width: 140px; padding: 5px 10px; border: 1px solid #c8d3ce; border-radius: 6px; }
.speed { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; color: #4a5a54; }
button { padding: 5px 14px; border: 1px solid #c8d3ce; border-radius: 6px; background: #fff; color: #192f38; cursor: pointer; }
button.primary { border-color: #1b6b4a; color: #1b6b4a; }
button:disabled { opacity: 0.5; cursor: default; }
.metrics { display: flex; gap: 16px; flex-wrap: wrap; font-size: 12px; color: #6b7a74; }
.status { margin: 0; font-size: 12px; color: #4a5a54; }
</style>
