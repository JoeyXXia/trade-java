<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
const id = ref(''); const router = useRouter()
function open() { if (/^[1-9][0-9]*$/.test(id.value)) void router.push(`/orders/${id.value}/timeline`) }
</script>
<template><section class="panel"><h1>订单工作台</h1><form @submit.prevent="open"><label>订单编号 <input v-model="id" aria-label="订单编号" inputmode="numeric" pattern="[1-9][0-9]*" required></label><button>打开订单</button></form></section></template>
