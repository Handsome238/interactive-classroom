<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import type { components } from '../../../shared/api/generated'
import type { SubmitPhase } from '../state/answer-submit'

type Round = components['schemas']['Round']
type Answer = components['schemas']['Answer']

const props = defineProps<{
  round: Round
  selected: string[]
  remaining: number | null
  submitted: Answer | null
  disabled: boolean
  phase: SubmitPhase
  canSubmit: boolean
  message: string
}>()
const emit = defineEmits<{ select: [optionIds: string[]]; submit: [] }>()

/** 提交失败时把焦点移到错误提示，键盘与读屏用户不必自己寻找错误位置。 */
const alertElement = ref<HTMLElement | null>(null)
watch(() => props.message, value => {
  if (!value) return
  void nextTick(() => alertElement.value?.focus())
})

const multiple = computed(() => props.round.type === 'MULTIPLE')
const revealed = computed(() => props.round.state === 'REVEALED')
const correct = computed(() => new Set(props.round.solution?.correctOptionIds ?? []))
const locked = computed(() => props.disabled || props.submitted !== null)

const stateLabel = computed(() => {
  if (props.round.state === 'REVEALED') return '已公布'
  if (props.round.state === 'CLOSED') return '本轮已截止'
  if (props.remaining !== null && props.remaining <= 0) return '本轮已截止'
  return '作答中'
})

const timeText = computed(() => {
  if (props.remaining === null) return ''
  const total = Math.max(0, Math.ceil(props.remaining / 1000))
  const hours = Math.floor(total / 3600)
  const minutes = Math.floor((total % 3600) / 60)
  const seconds = total % 60
  const pad = (value: number) => String(value).padStart(2, '0')
  return hours > 0 ? `${hours}:${pad(minutes)}:${pad(seconds)}` : `${pad(minutes)}:${pad(seconds)}`
})

function choose(optionId: string, checked: boolean) {
  if (locked.value) return
  if (multiple.value) {
    const next = new Set(props.selected)
    if (checked) next.add(optionId)
    else next.delete(optionId)
    emit('select', [...next])
    return
  }
  emit('select', checked ? [optionId] : [])
}

function optionClass(optionId: string) {
  return {
    chosen: props.selected.includes(optionId),
    correct: revealed.value && correct.value.has(optionId),
    wrong: revealed.value && props.selected.includes(optionId) && !correct.value.has(optionId),
  }
}
</script>

<template>
  <section class="round-card" :data-state="round.state">
    <header>
      <span class="badge">{{ stateLabel }}</span>
      <span v-if="remaining !== null && round.state === 'OPEN'" class="time" aria-live="off">
        剩余 {{ timeText }}
      </span>
      <span class="meta">{{ multiple ? '多选' : '单选' }} · {{ round.eligibleCount }} 人在册</span>
    </header>

    <p v-if="!round.eligible" class="notice" role="status">
      本轮不参与作答，从下一轮开始计入。
    </p>

    <h2 class="stem">{{ round.stem }}</h2>

    <fieldset class="options" :disabled="locked">
      <legend class="legend">请选择{{ multiple ? '一个或多个' : '一个' }}选项</legend>
      <label
        v-for="option in round.options"
        :key="option.optionId"
        class="option"
        :class="optionClass(option.optionId)"
      >
        <input
          :type="multiple ? 'checkbox' : 'radio'"
          :name="round.roundId"
          :value="option.optionId"
          :checked="selected.includes(option.optionId)"
          :disabled="locked"
          @change="choose(option.optionId, ($event.target as HTMLInputElement).checked)"
        />
        <span class="text">{{ option.text }}</span>
        <span v-if="revealed && correct.has(option.optionId)" class="mark" aria-label="正确答案">✓</span>
      </label>
    </fieldset>

    <p v-if="submitted" class="submitted" role="status">
      已提交，服务端受理时间 {{ new Date(submitted.acceptedAt).toLocaleTimeString() }}
    </p>

    <div v-if="round.state === 'OPEN' && !submitted" class="submit-row">
      <button
        type="button"
        :disabled="!canSubmit || selected.length === 0 || phase === 'submitting'"
        :aria-describedby="message ? 'round-submit-error' : undefined"
        @click="emit('submit')"
      >
        {{ phase === 'submitting' ? '正在确认…' : '提交答案' }}
      </button>
      <span v-if="phase === 'submitting'" class="hint" role="status">等收到服务端回执才算提交成功</span>
      <span v-else-if="selected.length === 0" class="hint">先选择选项</span>
    </div>

    <p
      v-if="message"
      id="round-submit-error"
      ref="alertElement"
      class="hint error-text"
      role="alert"
      tabindex="-1"
    >
      {{ message }}
    </p>

    <p v-if="revealed && round.solution" class="solution">
      <strong>正确答案：</strong>{{ round.solution.correctOptionIds.join('、') }}
      <span v-if="round.solution.explanation">—— {{ round.solution.explanation }}</span>
    </p>
  </section>
</template>

<style scoped>
.round-card { border: 1px solid #d8e0dc; border-radius: 12px; padding: 20px; background: #fff; }
header { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 12px; }
.badge { padding: 2px 10px; border-radius: 999px; background: #e8f3ee; color: #1b6b4a; font-size: 13px; }
.round-card[data-state='CLOSED'] .badge { background: #f3ece8; color: #8a4b2a; }
.round-card[data-state='REVEALED'] .badge { background: #e8ecf7; color: #2b4a8a; }
.time { font-variant-numeric: tabular-nums; font-weight: 600; }
.meta { margin-left: auto; color: #6b7a74; font-size: 13px; }
.stem { margin: 0 0 16px; font-size: 18px; line-height: 1.6; }
.legend { color: #6b7a74; font-size: 13px; padding: 0; }
.options { border: 0; margin: 0; padding: 0; display: grid; gap: 8px; }
.option { display: flex; align-items: center; gap: 10px; margin: 0; padding: 12px 14px; border: 1px solid #d8e0dc; border-radius: 8px; cursor: pointer; font-weight: 400; }
.option input { width: auto; padding: 0; margin: 0; flex: 0 0 auto; }
.option.chosen { border-color: #1b6b4a; background: #f3f8f5; }
.option.correct { border-color: #1b6b4a; background: #e8f3ee; }
.option.wrong { border-color: #b3402f; background: #faf0ee; }
.option:has(input:disabled) { cursor: default; }
.text { flex: 1; }
.mark { color: #1b6b4a; font-weight: 700; }
.notice { padding: 8px 12px; border-radius: 8px; background: #fdf6e3; color: #7a5b1b; }
.submitted { margin: 16px 0 0; color: #1b6b4a; }
.submit-row { display: flex; align-items: center; gap: 12px; margin-top: 16px; }
.hint { font-size: 13px; color: #6b7a74; }
.error-text { color: #b3402f; }
.solution { margin: 12px 0 0; padding: 12px; border-radius: 8px; background: #f3f8f5; }
</style>
