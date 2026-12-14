<script setup lang="ts">
// 引入 antd 中文语言包
import zhCN from 'ant-design-vue/es/locale/zh_CN'
// 引入 dayjs 和 dayjs中文包
import dayjs from 'dayjs'
import 'dayjs/locale/zh-cn'
import BasicLayout from '@/layout/BasicLayout.vue'

// 设置 dayjs 全局中文，日期选择器、日历组件才会中文显示
dayjs.locale('zh-cn')

const locale = zhCN
</script>
<template>
  <!-- 全局配置国际化，整个应用全部生效 -->
  <a-config-provider :locale="locale">
    <BasicLayout />
  </a-config-provider>
</template>

<style>
/* 全局样式优化 */
* {
  box-sizing: border-box;
}

body {
  margin: 0;
  padding: 0;
  font-family:
    -apple-system, BlinkMacSystemFont, 'Segoe UI', 'Roboto', 'Oxygen', 'Ubuntu', 'Cantarell',
    'Fira Sans', 'Droid Sans', 'Helvetica Neue', sans-serif;
  -webkit-font-smoothing: antialiased;
  -moz-osx-font-smoothing: grayscale;
  overflow-x: hidden;
}

html {
  overflow-x: hidden;
}
</style>
