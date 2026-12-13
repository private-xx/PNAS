<script setup lang="ts">
import { useId } from 'vue'

const id = useId()
</script>

<template>
  <svg viewBox="0 0 72 72" aria-hidden="true">
    <defs>
      <linearGradient :id="`${id}-brandBlue`" x1=".23" y1="0" x2=".75" y2="1">
        <stop stop-color="#72daff" />
        <stop offset=".53" stop-color="#238bff" />
        <stop offset="1" stop-color="#165de4" />
      </linearGradient>
      <linearGradient :id="`${id}-snow`" x1=".25" y1=".15" x2=".42" y2="1">
        <stop stop-color="#fff" />
        <stop offset="1" stop-color="#cbe9ff" />
      </linearGradient>
    </defs>
    <rect x="1" y="1" width="70" height="70" rx="19" :fill="`url(#${id}-brandBlue)`" />
    <rect x="2" y="2" width="68" height="68" rx="18" stroke="#fff" stroke-opacity=".3" fill="none" />
    <path d="M21 51a11 11 0 0 1-.9-21.9A16.8 16.8 0 0 1 52.3 32a9.6 9.6 0 0 1-.4 19Z" :fill="`url(#${id}-snow)`" />
    <path d="M10 42C14 37 20 36 28 40L39 45Q52 52 61 41Q60 51 49 51H21Q12 51 10 42" fill="#fff" />
    <path d="M20 29C27 28 33 31 36 37C30 32 26 32 19 33Z" fill="#fff" opacity=".65" />
  </svg>
</template>
