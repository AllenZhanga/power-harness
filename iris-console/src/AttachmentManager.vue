<script setup lang="ts">
import { ref } from "vue";
import { api, act, notice, time } from "./api";
import { confirmAction } from "./dialogs";
const emit = defineEmits<{ removed: [id: string] }>();
const open = ref(false),
  busy = ref(false),
  more = ref(false);
const files = ref<any[]>([]);
async function load(append = false) {
  if (!append) files.value = [];
  const page = await api("/media?cursor=" + files.value.length);
  files.value.push(...page.items);
  more.value = page.has_more;
}
async function submit(action: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  try {
    await act(action);
  } finally {
    busy.value = false;
  }
}
async function remove(file: any) {
  if (
    !(await confirmAction(
      "删除附件？",
      "将永久删除“" + file.filename + "”及其存储文件，无法恢复。",
      "删除附件",
    ))
  )
    return;
  await submit(async () => {
    await api(`/media/${file.id}?expected_status=${file.status}`, "DELETE");
    emit("removed", file.id);
    files.value = files.value.filter((f) => f.id !== file.id);
    notice.value = "附件已删除";
  });
}
</script>
<template>
  <BaseButton
    @click="
      open = true;
      submit(() => load());
    "
    >附件管理</BaseButton
  >
  <BaseDrawer v-model="open" title="附件管理" :busy="busy">
    <p class="hint">
      已被引用的附件无法删除。控制台临时附件超过 24 小时仍未被引用时会自动清理。
    </p>
    <div v-for="file in files" :key="file.id" class="file-row">
      <div>
        <strong>{{ file.filename }}</strong>
        <small
          >{{ file.app_name }} · {{ Math.ceil(file.size_bytes / 1024) }} KB ·
          {{
            file.status === "uploading"
              ? "上传中"
              : file.resource_kind === "console_temp"
                ? "控制台上传"
                : "已上传"
          }}</small
        >
        <small>{{ time(file.created_at) }} · {{ file.id }}</small>
      </div>
      <BaseButton class="small danger" :disabled="busy" @click="remove(file)"
        >删除附件</BaseButton
      >
    </div>
    <p v-if="!busy && !files.length" class="hint">暂无附件</p>
    <BaseButton v-if="more" :disabled="busy" @click="submit(() => load(true))"
      >加载更多</BaseButton
    >
  </BaseDrawer>
</template>
<style scoped>
.file-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
  padding: 14px 0;
  border-bottom: 1px solid var(--line);
  overflow-wrap: anywhere;
}
small {
  display: block;
  margin-top: 5px;
  color: var(--muted);
}
</style>
