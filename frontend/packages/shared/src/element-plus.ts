import type { App, Plugin } from 'vue'
import {
  ElAlert,
  ElButton,
  ElCard,
  ElCheckbox,
  ElCol,
  ElCollapse,
  ElCollapseItem,
  ElConfigProvider,
  ElDatePicker,
  ElDescriptions,
  ElDescriptionsItem,
  ElDivider,
  ElDrawer,
  ElDropdown,
  ElDropdownItem,
  ElDropdownMenu,
  ElEmpty,
  ElForm,
  ElFormItem,
  ElIcon,
  ElInput,
  ElInputNumber,
  ElLoading,
  ElMenu,
  ElMenuItem,
  ElOption,
  ElPagination,
  ElRadioButton,
  ElRadioGroup,
  ElRow,
  ElSelect,
  ElSwitch,
  ElTable,
  ElTableColumn,
  ElTabs,
  ElTabPane,
  ElTag,
} from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'

const plugins: Plugin[] = [
  ElAlert, ElButton, ElCard, ElCheckbox, ElCol, ElCollapse, ElCollapseItem, ElConfigProvider,
  ElDatePicker, ElDescriptions, ElDescriptionsItem, ElDivider, ElDrawer, ElDropdown, ElDropdownItem,
  ElDropdownMenu, ElEmpty, ElForm, ElFormItem, ElIcon, ElInput, ElInputNumber, ElLoading, ElMenu,
  ElMenuItem, ElOption, ElPagination, ElRadioButton, ElRadioGroup, ElRow, ElSelect, ElSwitch,
  ElTable, ElTableColumn, ElTabs, ElTabPane, ElTag,
]

export function installElementPlus(app: App) {
  plugins.forEach((plugin) => app.use(plugin))
}

export { zhCn }
