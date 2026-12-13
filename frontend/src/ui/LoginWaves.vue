<script setup lang="ts">
import { useAppearance } from './theme'

const { dark } = useAppearance()
</script>

<template>
  <svg viewBox="0 0 1600 1000" preserveAspectRatio="xMidYMid slice" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">
    <defs>
      <linearGradient id="sky" x1=".15" y1=".25" x2=".66" y2="1">
        <stop :stop-color="dark ? '#071532' : '#cdeaff'" />
        <stop offset=".42" :stop-color="dark ? '#253868' : '#faf5ee'" />
        <stop offset="1" :stop-color="dark ? '#102968' : '#94c9ff'" />
      </linearGradient>
      <linearGradient id="ribbon" x1="0" y1="0" x2=".37" y2="1">
        <stop :stop-color="dark ? '#4b66c5' : '#f8feff'" />
        <stop offset=".32" :stop-color="dark ? '#254794' : '#8ed8ff'" />
        <stop offset="1" :stop-color="dark ? '#141753' : '#3878fc'" />
      </linearGradient>
      <linearGradient id="sea" x1="0" y1="0" x2="1" y2=".72">
        <stop :stop-color="dark ? '#215ec5' : '#82d7ff'" />
        <stop offset=".6" :stop-color="dark ? '#202680' : '#407ef4'" />
        <stop offset="1" :stop-color="dark ? '#070d38' : '#2253d6'" />
      </linearGradient>
      <linearGradient id="sail" x1=".1" y1=".18" x2=".77" y2=".9">
        <stop :stop-color="dark ? '#463177' : '#fff6e9'" />
        <stop offset=".36" :stop-color="dark ? '#715899' : '#ffcebd'" />
        <stop offset=".65" :stop-color="dark ? '#394986' : '#c0bafa'" />
        <stop offset="1" :stop-color="dark ? '#2847a7' : '#729bf5'" />
      </linearGradient>
      <linearGradient id="light" x1=".33" y1="0" x2=".5" y2="1">
        <stop :stop-color="dark ? '#1470b7' : '#b4f6fc'" />
        <stop offset="1" :stop-color="dark ? '#111b5a' : '#4273f2'" />
      </linearGradient>
      <radialGradient id="halo">
        <stop :stop-color="dark ? '#194888' : '#ffffff'" />
        <stop offset="1" stop-color="#fff" stop-opacity="0" />
      </radialGradient>
      <filter id="blur">
        <feGaussianBlur stdDeviation="38" />
      </filter>
    </defs>
    <rect width="1600" height="1000" fill="url(#sky)" />
    <ellipse cx="440" cy="128" rx="645" ry="690" fill="url(#halo)" />
    <path d="M-160 145C430 78 375 717 1065 443Q1574 199 1780 586L1800 1300H-200Z" fill="url(#sail)" />
    <path d="M-60 170C380 181 342 669 1197 514L1432 1450H-89Z" fill="url(#ribbon)" />
    <path d="M-90 413C410 332 559 912 1054 544S1493 -144 1849 -53V1160H-80Z" fill="url(#ribbon)" />
    <path d="M-130 286C320 256 583 920 1149 506S1507 14 1800 32L1773 1220H-139Z" fill="url(#light)" opacity=".8" />
    <path d="M-40 710C356 195 713 1018 1310 294Q1520 31 1773 28" fill="none" :stroke="dark ? '#519cfc' : '#d8fcff'" stroke-width="76" opacity=".7" filter="url(#blur)" />
    <path d="M-125 477C463 277 837 1273 1420 417C1576 188 1735 170 1800 178V1200H-115Z" fill="url(#sea)" />
    <path d="M-135 1041C354 319 873 1363 1330 723Q1592 355 1770 390L1828 1226H-104Z" fill="url(#ribbon)" opacity=".79" />
    <path d="M-145 1055C322 576 658 1228 1140 811C1510 494 1528 709 1780 569V1184H-158Z" fill="url(#sea)" opacity=".85" />
    <ellipse cx="208" cy="364" rx="780" ry="520" fill="url(#halo)" opacity=".25" />
  </svg>
</template>
