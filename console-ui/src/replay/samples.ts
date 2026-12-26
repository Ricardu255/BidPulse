import type { BidTrace } from '@/api/types'

// Recorded by BidService.bid(request, true) against the integration fixtures.
// Omit the request ID and wall-clock timestamp. Keep observed stage timings.
type Replay = Omit<BidTrace, 'requestId' | 'ts'>

export const samples: Replay[] = [
  {
    outcome: 'WIN',
    fallbackReason: null,
    candidateCnt: 3,
    matchCnt: 3,
    winnerAdId: 900001,
    winBid: 5.0,
    payPrice: 0.51,
    priceMode: 1,
    candidates: [
      { adId: 900001, bid: 5.0, price: 0.51, result: 'SUCCESS' },
    ],
    steps: [
      { stage: '检索', detail: '命中候选 3 条', costMs: 134 },
      { stage: '预热', detail: '候选预算 key 已就绪（3 条）', costMs: 0 },
      { stage: '成交', detail: '二价成交 0.51 元（胜出价 5.0000）', costMs: 59 },
    ],
    timings: { dbMs: 134, redisMs: 59, totalMs: 205 },
  },
  {
    outcome: 'WIN',
    fallbackReason: null,
    candidateCnt: 3,
    matchCnt: 3,
    winnerAdId: 900002,
    winBid: 0.5,
    payPrice: 0.11,
    priceMode: 1,
    candidates: [
      { adId: 900001, bid: 5.0, price: 0.51, result: 'FREQ_CAPPED' },
      { adId: 900002, bid: 0.5, price: 0.11, result: 'SUCCESS' },
    ],
    steps: [
      { stage: '检索', detail: '命中候选 3 条', costMs: 0 },
      { stage: '预热', detail: '候选预算 key 已就绪（3 条）', costMs: 0 },
      { stage: '成交', detail: '二价成交 0.11 元（胜出价 0.5000）', costMs: 5 },
    ],
    timings: { dbMs: 0, redisMs: 5, totalMs: 5 },
  },
  {
    outcome: 'FALLBACK',
    fallbackReason: 'REDIS_UNAVAILABLE',
    candidateCnt: 3,
    matchCnt: 3,
    winnerAdId: null,
    winBid: null,
    payPrice: null,
    priceMode: 2,
    candidates: [
      { adId: 900001, bid: 5.0, price: 0.51, result: 'REDIS_ERROR' },
    ],
    steps: [
      { stage: '检索', detail: '命中候选 3 条', costMs: 0 },
      { stage: '预热', detail: '候选预算 key 已就绪（3 条）', costMs: 0 },
      { stage: '兜底', detail: '返回兜底广告：REDIS_UNAVAILABLE', costMs: 1 },
    ],
    timings: { dbMs: 0, redisMs: 1, totalMs: 1 },
  },
]
