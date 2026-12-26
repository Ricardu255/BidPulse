<script setup lang="ts">
import { computed, ref } from 'vue'
import PulseMark from '@/components/PulseMark.vue'
import { money } from '@/format'
import { samples } from './samples'

const source = 'https://github.com/Ricardu255/BidPulse'
const cases = [
  {
    name: '二价成交', trigger: '首次请求',
    title: '出价 5 元，为什么只付 0.51 元？',
    detail: '最高出价决定谁先参与裁决。预算充足时，胜出者只需比下一名多付 1 分，且不会超过自己的出价。',
    formula: 'min(5.00, 0.50 + 0.01) = 0.51',
  },
  {
    name: '频控顺延', trigger: '同一用户第 4 次请求',
    title: '出价最高的广告，为什么落选了？',
    detail: '同一用户在本小时已看到第一名 3 次。频控拦截后，第二名按第三名的有效出价加 1 分成交。',
    formula: 'min(0.50, 0.10 + 0.01) = 0.11',
  },
  {
    name: '故障兜底', trigger: 'Redis 连接不可用',
    title: '预算无法确认时，还会扣钱吗？',
    detail: '测试中停止了 Redis 客户端连接。引擎无法确认预算和频次，结束本次竞价并返回兜底广告，轨迹中没有成交价。',
    formula: 'REDIS_UNAVAILABLE → FALLBACK',
  },
]
const selected = ref(0)
const scene = computed(() => cases[selected.value])
const trace = computed(() => samples[selected.value])
// Lower-ranked ads may set the price without appearing in the attempted-candidate trace.
const bids = [{ id: 900001, bid: 5 }, { id: 900002, bid: 0.5 }, { id: 900003, bid: 0.1 }]
const labels = {
  SUCCESS: '成交', FREQ_CAPPED: '频次超限', REDIS_ERROR: '连接异常',
  INSUFFICIENT: '预算不足', NEEDS_SEED: '预算待恢复',
}
const rows = computed(() => bids.map((ad, i) => {
  const attempt = trace.value.candidates.find(item => item.adId === ad.id)
  const setsPrice = trace.value.winnerAdId === bids[i - 1]?.id
  return { ...ad, status: attempt ? labels[attempt.result] : setsPrice ? '定价参考' : '未参与裁决',
    role: attempt?.result ?? (setsPrice ? 'reference' : '') }
}))
</script>

<template>
  <header>
    <div class="wrap">
      <nav>
        <div class="logo"><PulseMark /> BidPulse</div>
        <a :href="source">GitHub 源码 <span aria-hidden="true">↗</span></a>
      </nav>
      <div class="mast">
        <div>
          <small>RTB &nbsp; / &nbsp; AUCTION REPLAY</small>
          <h1>一场竞价，三种结果</h1>
          <p>切换请求条件，看看谁会胜出、最终付多少。</p>
        </div>
        <svg viewBox="0 0 460 140" class="signal" aria-hidden="true" fill="none">
          <defs>
            <pattern id="dots" width="14" height="14" patternUnits="userSpaceOnUse">
              <circle cx="7" cy="7" r="1" fill="#91b3ff" opacity=".36"/>
            </pattern>
            <linearGradient id="line"><stop stop-color="#7391ff" stop-opacity=".08"/><stop offset=".62" stop-color="#98bbff"/><stop offset="1" stop-color="#51e5da"/></linearGradient>
          </defs>
          <rect width="460" height="140" fill="url(#dots)"/>
          <g stroke="url(#line)" stroke-width="2.5">
            <path d="M4 26H86C146 26 114 70 176 70H223"/>
            <path d="M4 114H86C146 114 114 70 176 70H223"/>
            <path d="M4 70H178L190 51 205 93 223 70H430"/>
          </g>
          <path d="M283 17L336 70 283 123 230 70Z" stroke="#7499ff" stroke-opacity=".55"/>
          <path d="M283 29L324 70 283 111 242 70Z" fill="#264eb6" stroke="#8eb0ff"/>
          <path d="M270 70l9 9 18-19" stroke="white" stroke-width="4" stroke-linecap="round"/>
          <g fill="#b1cbff"><circle cx="86" cy="26" r="4"/><circle cx="86" cy="114" r="4"/><circle cx="86" cy="70" r="4"/></g>
          <circle cx="422" cy="70" r="11" fill="#4ef1c5" opacity=".2"/>
          <circle cx="422" cy="70" r="5" fill="#70ffe2"/>
        </svg>
      </div>
    </div>
  </header>
  <main class="wrap">
    <div class="cases" role="group" aria-label="选择回放场景">
      <button v-for="(item, i) in cases" :key="item.name" :aria-pressed="selected === i" @click="selected = i">
        <span>0{{ i + 1 }}</span>
        <span class="case-name"><strong>{{ item.name }}</strong><small>{{ item.trigger }}</small></span>
      </button>
    </div>
    <section class="workbench" aria-live="polite">
      <article class="verdict">
        <div class="eyebrow">{{ scene.trigger }}</div>
        <h2>{{ scene.title }}</h2>
        <p>{{ scene.detail }}</p>
        <code>{{ scene.formula }}</code>
        <div class="summary">
          <div><small>{{ trace.winnerAdId ? '成交价' : '竞价结果' }}</small>
            <strong>{{ trace.winnerAdId ? money(trace.payPrice) : '兜底' }}</strong></div>
          <div><small>胜出广告</small><b>{{ trace.winnerAdId ? '#' + trace.winnerAdId : '无' }}</b></div>
          <div><small>请求耗时</small><b>{{ trace.timings.totalMs }} ms</b></div>
        </div>
      </article>
      <article class="plot">
        <div class="head"><h2>候选出价</h2><small>匹配 {{ trace.matchCnt }} 条</small></div>
        <div class="row" v-for="row in rows" :key="row.id" :class="row.role">
          <div class="head">
            <b>#{{ row.id }}</b><em>{{ row.status }}</em><strong>{{ money(row.bid) }}</strong>
          </div>
          <div class="track"><div :style="{ width: row.bid / bids[0].bid * 100 + '%' }"></div></div>
        </div>
      </article>
    </section>
    <article class="log">
      <div class="head"><h2>决策轨迹</h2><small>本地实测 · 单次采样</small></div>
      <ol>
        <li v-for="step in trace.steps" :key="step.stage">
          <b>{{ step.stage }}</b><small v-if="step.stage !== '预热'">{{ step.costMs }} ms</small>
          <p>{{ step.stage === '预热' ? '尝试预热候选预算' : step.detail }}</p>
        </li>
      </ol>
    </article>
    <footer>
      <span>只读回放 · 使用隔离测试数据，不会发起投放或扣费。耗时仅代表该次请求。</span>
      <a :href="source + '/tree/main/src/main/java/com/bidpulse/bid'">查看竞价逻辑 ↗</a>
    </footer>
  </main>
</template>
