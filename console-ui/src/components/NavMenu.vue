<script setup lang="ts">
import { computed } from 'vue'
import { auth } from '@/auth'

defineProps<{ active: string }>()
const emit = defineEmits<{ (e: 'select'): void }>()

const isAdmin = computed(() => auth.user?.role === 'ADMIN')
</script>

<template>
  <el-menu :default-active="active" router class="nav" @select="emit('select')">
    <el-menu-item-group title="监控">
      <el-menu-item index="/overview">
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z" /></svg>
        竞价概览
      </el-menu-item>
      <el-menu-item index="/ops">
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M2 12h5l3-9 4 18 3-9h5" /></svg>
        运行监控
      </el-menu-item>
      <el-menu-item index="/data">
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M4 6c0-5 16-5 16 0s-16 5-16 0v12c0 5 16 5 16 0V6M4 12c0 5 16 5 16 0" /></svg>
        数据查询
      </el-menu-item>
      <el-menu-item v-if="isAdmin" index="/audit">
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M6 3h12a2 2 0 0 1 2 2v16H4V5a2 2 0 0 1 2-2zM8 8h8M8 12h4M9 16l2 2 4-4" /></svg>
        审计日志
      </el-menu-item>
    </el-menu-item-group>
    <el-menu-item-group title="投放">
      <el-menu-item index="/playground">
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M5 3l15 9-15 9z" /></svg>
        模拟竞价
      </el-menu-item>
      <el-menu-item index="/ads">
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M3 6v12h18V6zM7 14l3-4 3 4 3-3 2 3" /></svg>
        广告管理
      </el-menu-item>
      <el-menu-item index="/budget">
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M3 6v13h18V6H3l15-3v3M21 10h-7v5h7" /></svg>
        预算与频次
      </el-menu-item>
    </el-menu-item-group>
    <el-menu-item-group title="演示">
      <el-menu-item index="/experiments">
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M3 7h4m4 0h10M3 17h10m4 0h4M7 5h4v4H7zM13 15h4v4h-4z" /></svg>
        演示开关
      </el-menu-item>
    </el-menu-item-group>
  </el-menu>
</template>
