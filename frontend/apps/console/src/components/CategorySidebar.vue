<script setup lang="ts">
import { DArrowLeft, DArrowRight, Grid } from '@element-plus/icons-vue'
import { useSlots } from 'vue'
import { categoryColor, categoryIcon } from './catalogCategory'

export interface CategoryNavItem {
  id?: number
  name: string
  description?: string
  count: number
  sortOrder?: number
}

const props = defineProps<{
  categories: CategoryNavItem[]
  totalCount: number
  selected: string
  allActive?: boolean
  collapsed: boolean
  collapseKey: string
  quickTitle?: string
}>()
const emit = defineEmits<{
  select: [category: string]
  toggleCollapse: []
}>()
const slots = useSlots()
const navigationId = `category-navigation-${props.collapseKey}`

function categoryTitle(category: CategoryNavItem) {
  return props.collapsed ? `${category.name} (${category.count})` : category.description || category.name
}
</script>

<template>
  <aside class="market-cat-sider" :class="{ collapsed }">
    <div class="cat-sider-header">
      <span v-if="!collapsed" class="cat-header-title">接口分类大全</span>
      <button
        type="button"
        class="cat-collapse-btn"
        :title="collapsed ? '展开分类栏' : '收起分类栏'"
        :aria-label="collapsed ? '展开分类栏' : '收起分类栏'"
        :aria-expanded="!collapsed"
        :aria-controls="navigationId"
        @click="emit('toggleCollapse')"
      >
        <el-icon><component :is="collapsed ? DArrowRight : DArrowLeft" /></el-icon>
      </button>
    </div>
    <div :id="navigationId" class="cat-sider-scroll">
      <button
        type="button"
        class="cat-nav-item"
        :class="{ active: allActive ?? selected === '' }"
        :title="`所有接口 (${totalCount})`"
        :aria-pressed="allActive ?? selected === ''"
        @click="emit('select', '')"
      >
        <el-icon><Grid /></el-icon>
        <span class="cat-nav-name">所有接口</span>
        <span class="cat-nav-count">{{ totalCount }}</span>
      </button>
      <div v-for="category in categories" :key="category.name" class="cat-nav-row">
        <button
          type="button"
          class="cat-nav-item"
          :class="{ active: selected === category.name }"
          :title="categoryTitle(category)"
          :aria-pressed="selected === category.name"
          @click="emit('select', category.name)"
        >
          <span class="cat-icon" :style="{ color: categoryColor(category.name) }">
            <el-icon><component :is="categoryIcon(category.name)" /></el-icon>
          </span>
          <span class="cat-nav-name">{{ category.name }}</span>
          <span class="cat-nav-count">{{ category.count }}</span>
        </button>
        <span v-if="!collapsed && slots['category-actions']" class="cat-nav-actions" @click.stop>
          <slot name="category-actions" :category="category" />
        </span>
      </div>

      <template v-if="slots['quick-filters']">
        <div class="cat-divider" />
        <div v-if="quickTitle !== ''" class="cat-section-title">{{ quickTitle || '快捷筛选' }}</div>
        <slot name="quick-filters" />
      </template>
    </div>
  </aside>
</template>

<style>
.market-cat-sider {
  position: sticky;
  top: 0;
  max-height: calc(100vh - var(--app-header-height) - 32px);
  display: flex;
  flex-direction: column;
  background: #fff;
  border: 1px solid #edf0f5;
  border-radius: 10px;
  overflow: hidden;
}
.cat-sider-header {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 12px 10px 10px 14px;
  border-bottom: 1px solid #f2f4f7;
}
.market-cat-sider.collapsed .cat-sider-header { justify-content: center; padding: 10px 6px; }
.cat-header-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-secondary);
  letter-spacing: 0.5px;
  white-space: nowrap;
}
.cat-collapse-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--el-text-color-secondary);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}
.cat-collapse-btn:hover { background: #f0f5ff; color: #1677ff; }
.cat-collapse-btn:focus-visible, .cat-nav-item:focus-visible { outline: 2px solid #1677ff; outline-offset: -2px; }
.cat-sider-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 8px 10px 12px;
  scrollbar-width: thin;
  scrollbar-color: #d9dfe9 transparent;
}
.market-cat-sider.collapsed .cat-sider-scroll { padding: 8px 6px 12px; }
.cat-sider-scroll::-webkit-scrollbar { width: 5px; }
.cat-sider-scroll::-webkit-scrollbar-thumb { background: #d9dfe9; border-radius: 4px; }
.cat-sider-scroll::-webkit-scrollbar-track { background: transparent; }
.cat-divider { display: none; height: 1px; margin: 10px 6px; background: #edf0f5; }
.market-cat-sider.collapsed .cat-divider { display: block; }
.market-cat-sider.collapsed .cat-section-title,
.market-cat-sider.collapsed .cat-nav-name,
.market-cat-sider.collapsed .cat-nav-count,
.market-cat-sider.collapsed .category-management { display: none; }
.cat-section-title {
  padding: 4px 12px 8px;
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-secondary);
  letter-spacing: 0.5px;
}
.cat-nav-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 12px;
  margin-bottom: 2px;
  border: none;
  border-radius: 8px;
  background: transparent;
  color: var(--el-text-color-regular);
  font-size: 14px;
  cursor: pointer;
  transition: all 0.15s;
  position: relative;
  text-align: left;
}
.market-cat-sider.collapsed .cat-nav-item { justify-content: center; padding: 10px 0; gap: 0; }
.cat-nav-item:hover { background: #f5f8ff; color: #1677ff; }
.cat-nav-item.active { background: #e6f4ff; color: #1677ff; font-weight: 600; }
.cat-nav-item.active::before {
  content: '';
  position: absolute;
  left: 0;
  top: 7px;
  bottom: 7px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: #1677ff;
}
.cat-nav-row { display: flex; align-items: center; min-width: 0; }
.cat-nav-row .cat-nav-item { flex: 1; min-width: 0; }
.cat-nav-actions { display: inline-flex; align-items: center; flex: none; }
.cat-nav-actions .el-button { min-width: 20px; height: 22px; margin-left: 0; padding: 0 2px; }
.cat-icon { display: inline-flex; align-items: center; justify-content: center; flex: none; }
.cat-nav-name { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cat-nav-count {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  background: #f0f3f8;
  padding: 1px 7px;
  border-radius: 10px;
}
.cat-nav-item.active .cat-nav-count { background: #fff; color: #1677ff; }

@media (max-width: 900px) {
  .market-cat-sider { position: static; max-height: none; overflow: visible; }
  .cat-sider-header, .cat-section-title, .cat-divider,
  .market-cat-sider.collapsed .cat-divider { display: none; }
  .cat-sider-scroll, .market-cat-sider.collapsed .cat-sider-scroll {
    display: flex;
    gap: 6px;
    overflow-x: auto;
    overflow-y: visible;
    padding: 10px;
    scrollbar-width: thin;
  }
  .cat-nav-item, .market-cat-sider.collapsed .cat-nav-item {
    flex: none;
    width: auto;
    margin: 0;
    padding: 8px 12px;
    gap: 8px;
    white-space: nowrap;
  }
  .market-cat-sider.collapsed .cat-nav-name,
  .market-cat-sider.collapsed .cat-nav-count { display: inline; }
  .market-cat-sider.collapsed .category-management { display: block; }
  .category-management, .cat-nav-row { flex: none; }
  .cat-nav-item.active::before { display: none; }
  .cat-nav-name { flex: none; }
}
</style>
