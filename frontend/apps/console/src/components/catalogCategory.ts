import { Box, DataAnalysis, Folder, Grid, Lock, ShoppingCart, User, Wallet } from '@element-plus/icons-vue'
import type { Component } from 'vue'

export function categoryIcon(name?: string): Component {
  switch (name) {
    case '订单交易': return ShoppingCart
    case '用户会员': return User
    case '商品库存': return Box
    case '财务结算': return Wallet
    case '风控安全': return Lock
    case '运营分析': return DataAnalysis
    case '基础数据': return Grid
    default: return Folder
  }
}

export function categoryColor(name?: string): string {
  switch (name) {
    case '订单交易': return '#1677ff'
    case '用户会员': return '#722ed1'
    case '商品库存': return '#13c2c2'
    case '财务结算': return '#fa8c16'
    case '风控安全': return '#f5222d'
    case '运营分析': return '#52c41a'
    case '基础数据': return '#2f54eb'
    default: return '#597ef7'
  }
}
