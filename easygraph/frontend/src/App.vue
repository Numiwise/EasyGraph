<!--
  根组件：仅承载路由出口（与旧版 App.js 行为一致）
  Vue 3 SFC 写法：<script setup> + 模板
  ----------------------------------------------------------
  业务说明：
    这个文件是整个 SPA 的"根组件"。看上去只有一行模板，但它有一个
    重要职责 —— 通过 <router-view /> 决定当前 URL 应该显示哪个页面。
    vue-router 会监听 location.hash 的变化，并动态把对应的页面组件
    替换到 <router-view /> 这个位置。

  涉及的 Vue 3 基础概念：
    - <template>：单文件组件的 HTML 结构，必须有一个根元素（或 Fragment）。
    - <router-view />：vue-router 提供的内置组件，等价于"占位符"，
       路由表里配置哪个组件，这里就会渲染哪个组件。
    - <script setup>：Vue 3 推荐的"组合式 API 写法"，语法更简洁，
       顶层声明的变量自动暴露给模板使用。

  变更记录：
    曾经在这里挂过一个全局 GlobalNav 顶部导航条（所有页面共享）。
    用户反馈该方案不对：首页被压出一条空带、上方介绍内容被挤没；
    且"每个页面共享同一条 bar"不符合预期 —— 应该逐页因地制宜。
    已回滚：App.vue 恢复为纯 <router-view />，返回首页按钮由各页面
    在自己的合适位置自行提供（已有按钮的页面不重复加）。
-->
<template>
  <router-view />
</template>

<script setup>
// Vue 3 SFC 默认导出一个组件，无需 name
</script>
