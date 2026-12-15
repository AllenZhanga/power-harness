<script setup lang="ts">
import { useSubmission } from "./submission";
import { ref, onMounted, computed, watch } from "vue";
import SkillTrials from "./components/config/SkillTrials.vue";
import ConfigChecks from "./components/config/ConfigChecks.vue";
import { gaps } from "./components/config/model-checks";
import ConfigDocumentEditor from "./components/config/ConfigDocumentEditor.vue";
import { useRoute, useRouter } from "vue-router";
import { useResourcePage } from "./resourcePage";
import { confirmAction } from "./dialogs";
import {
  can,
  canDebug,
  api,
  act,
  notice,
  pretty,
  statusLabel,
  uploadMedia,
} from "./api";
const { busy, submit } = useSubmission();
const kinds = [
  ["all", "全部配置"],
  ["agent", "Agent"],
  ["model", "模型服务"],
  ["tool", "工具"],
  ["skill", "技能 Skill"],
  ["policy", "高级策略"],
  ["workspace", "默认配置"],
];
const router = useRouter();
const route = useRoute(),
  query = ref("");
const selectedKind = ref("agent"),
  showInactive = ref(false),
  items = ref<any[]>([]),
  selected = ref<any>(null),
  version = ref<any>(null),
  document = ref(""),
  validation = ref<any>(null),
  probe = ref<any>(null),
  creating = ref(false);
const newKind = ref("agent"),
  newKey = ref(""),
  newName = ref(""),
  versionKey = ref(""),
  importing = ref(false),
  importText = ref("");
const filtered = computed(() =>
  items.value.filter(
    (x) =>
      (showInactive.value || x.status === "active") &&
      (selectedKind.value === "all" || x.kind === selectedKind.value) &&
      (!query.value ||
        (x.config_key + " " + x.name)
          .toLowerCase()
          .includes(query.value.toLowerCase())),
  ),
);
const executors = ref<string[]>([]);
const ready = ref(false);
const savedDocument = ref("");
const apiKey = ref("");
const problem = ref("");
const editorKey = ref(0);
const dirty = computed(
  () =>
    !!apiKey.value || !!problem.value || document.value !== savedDocument.value,
);
const agentHeader = ref<HTMLElement>();
function goToActions() {
  agentHeader.value?.focus({ preventScroll: true });
  agentHeader.value?.scrollIntoView({ block: "start" });
}
const isTools = computed(() => ["tool", "skill"].includes(selectedKind.value));
const isAgent = computed(() => selected.value?.kind === "agent");
const viewingHistory = computed(
  () =>
    version.value?.status === "published" &&
    selected.value?.published_version_id !== version.value.id,
);
const detailStatus = computed(() => {
  if (problem.value) return "请修正" + problem.value;
  if (dirty.value) return "修改尚未保存";
  if (viewingHistory.value) return "历史版本 · 新会话没有使用这个版本";
  if (version.value?.status === "published") return "已发布 · 可新建草稿调整";
  if (isAgent.value && !version.value) return "草稿 · 请确认对话模型后发布";
  return "草稿 · 尚未影响正在使用的版本";
});
const kindLabel = (kind: string) =>
  kinds.find((x) => x[0] === kind)?.[1] || kind;
const autoVersion = () =>
  new Date()
    .toISOString()
    .replace(/[-:.TZ]/g, "")
    .slice(0, 14) +
  "-" +
  crypto.randomUUID().slice(0, 4);
const {
  id: detailId,
  open,
  back,
  canLeave,
} = useResourcePage(
  () =>
    !!(dirty.value && selected.value && version.value?.status !== "published"),
);
async function switchVersion(event: Event) {
  const control = event.target as HTMLSelectElement;
  const next = selected.value.versions.find((v: any) => v.id === control.value);
  control.value = version.value.id;
  if (next && (await canLeave())) chooseVersion(next);
}
function startCreate() {
  creating.value = true;
  apiKey.value = "";
  selected.value = null;
  newKind.value = selectedKind.value === "all" ? "agent" : selectedKind.value;
  newKey.value = "config-" + crypto.randomUUID().slice(0, 8);
  newName.value = "";
}
async function load() {
  const [configs, catalog] = await Promise.all([
    api("/configs"),
    api("/tool-executors"),
  ]);
  items.value = configs.items;
  executors.value = catalog.items;
}
async function syncPage() {
  const kind =
    typeof route.query.kind === "string" ? route.query.kind : "agent";
  if (kind !== selectedKind.value) query.value = "";
  selectedKind.value = kind;
  apiKey.value = "";
  selected.value = null;
  creating.value = importing.value = false;
  const id = detailId.value;
  if (!id) return;
  const itemKind = items.value.find((it) => it.id === id)?.kind;
  if (itemKind && itemKind !== kind && kind !== "all") {
    await router.replace({ query: { ...route.query, kind: itemKind } });
    return;
  }
  const item = await api("/configs/" + id);
  if (id !== detailId.value) return;
  const current =
    item.versions.find((v: any) => v.status === "draft") ||
    item.versions.find((v: any) => v.id === item.published_version_id) ||
    item.versions[0];
  const initial = current ? null : await api("/config-templates/" + item.kind);
  if (id !== detailId.value) return;
  selected.value = item;
  chooseVersion(current);
  if (initial) savedDocument.value = document.value = pretty(initial);
}
function chooseVersion(v: any) {
  apiKey.value = "";
  problem.value = "";
  editorKey.value++;
  versionKey.value = v ? "" : autoVersion();
  version.value = v;
  document.value = pretty(v?.document || {});
  validation.value = v?.validation || null;
  probe.value = null;
  savedDocument.value = document.value;
}
function openCreated(id: string) {
  const kind =
    items.value.find((item) => item.id === id)?.kind ?? selectedKind.value;
  return router.push({ path: "/configs", query: { kind, id } });
}
async function create() {
  await submit(async () => {
    const out = await api("/configs", "POST", {
      kind: newKind.value,
      config_key: newKey.value,
      name: newName.value,
    });
    await load();
    creating.value = false;
    await openCreated(out.id);
    if (newKind.value !== "agent")
      notice.value = "配置已创建，请添加第一个草稿版本";
  });
}
async function persistDraft() {
  const payload = {
    document: JSON.parse(document.value),
    ...(selected.value.kind === "model" && apiKey.value
      ? { api_key: apiKey.value }
      : {}),
  };
  const path = `/configs/${selected.value.id}/versions`;
  if (version.value?.status === "draft") {
    version.value = await api(`${path}/${version.value.id}`, "PATCH", {
      expected_version: version.value.version,
      ...payload,
    });
  } else {
    if (!versionKey.value) throw Error("请填写新版本号");
    version.value = await api(path, "POST", {
      version_key: versionKey.value,
      ...payload,
    });
    versionKey.value = "";
  }
  apiKey.value = "";
  savedDocument.value = document.value = pretty(version.value.document);
  validation.value = probe.value = null;
}
async function save() {
  if (problem.value) return;
  await submit(async () => {
    await persistDraft();
    await load();
    selected.value = await api("/configs/" + selected.value.id);
    notice.value = "草稿已保存";
    if (isAgent.value) window.scrollTo({ top: 0 });
  });
}
async function newDraft() {
  if (!(await canLeave())) return;
  if (dirty.value) document.value = savedDocument.value;
  apiKey.value = "";
  problem.value = "";
  editorKey.value++;
  version.value = null;
  validation.value = null;
  probe.value = null;
  versionKey.value = autoVersion();
  savedDocument.value = document.value;
  notice.value = isAgent.value
    ? ""
    : "可以直接编辑，保存草稿后不会影响正在使用的版本";
}
async function validate() {
  await submit(async () => {
    validation.value = await api(
      `/configs/${selected.value.id}/versions/${version.value.id}/validate`,
      "POST",
    );
    notice.value = validation.value.valid
      ? "校验通过，可以发布"
      : "校验未通过，请检查错误";
  });
}
async function publish() {
  await submit(async () => {
    const out = await api(
      `/configs/${selected.value.id}/versions/${version.value.id}/publish`,
      "POST",
      {
        expected_version: version.value.version,
        validated_digest: validation.value?.digest || version.value.digest,
      },
    );
    await load();
    selected.value = await api("/configs/" + selected.value.id);
    chooseVersion(out);
    notice.value = "版本已发布，新会话使用新版本；已有会话保持原配置";
  });
}
async function saveAndPublish() {
  if (problem.value) return;
  await submit(async () => {
    if (version.value?.status !== "draft" || dirty.value) {
      if (!version.value && !versionKey.value && isAgent.value)
        versionKey.value = autoVersion();
      await persistDraft();
      selected.value = await api("/configs/" + selected.value.id);
    }
    const current = version.value;
    validation.value = await api(
      `/configs/${selected.value.id}/versions/${current.id}/validate`,
      "POST",
    );
    if (!validation.value.valid) {
      notice.value = "检查未通过，请按下方原因调整";
      return;
    }
    const published = await api(
      `/configs/${selected.value.id}/versions/${current.id}/publish`,
      "POST",
      {
        expected_version: current.version,
        validated_digest: validation.value.digest,
      },
    );
    await load();
    selected.value = await api("/configs/" + selected.value.id);
    chooseVersion(published);
    notice.value = "版本已发布，新会话生效；已有会话继续使用原版本";
    window.scrollTo({ top: 0 });
  });
}
async function testConnection() {
  await submit(async () => {
    probe.value = await api(
      `/configs/${selected.value.id}/versions/${version.value.id}/probe`,
      "POST",
    );
    notice.value = "模型连接探测完成";
  });
}
async function importBundle() {
  await submit(async () => {
    const r = await api(
      "/configs/imports",
      "POST",
      JSON.parse(importText.value),
    );
    importing.value = false;
    await load();
    if (r.items[0]?.config_id) await openCreated(r.items[0].config_id);
    notice.value = `已导入 ${r.items.length} 项配置，请检查并发布`;
  });
}
async function removeConfig(whole: boolean) {
  const c = selected.value,
    v = version.value;
  const label = whole
    ? "删除配置"
    : v.status === "draft"
      ? "删除草稿"
      : "删除历史版本";
  const target = whole
    ? c.kind === "model"
      ? "全部版本和关联的模型密钥"
      : "全部版本"
    : "版本 " + v.version_key;
  if (
    !(await confirmAction(
      label + "？",
      "将永久删除“" + c.name + "”的" + target + "。此操作无法恢复。",
      label,
    ))
  )
    return;
  let removed = false;
  await submit(async () => {
    const url = whole
      ? `/configs/${c.id}?expected_version=${c.version}&versions_token=${c.versions_token}`
      : `/configs/${c.id}/versions/${v.id}?expected_version=${v.version}`;
    await api(url, "DELETE");
    if (whole) {
      selected.value = null;
      removed = true;
    }
    await load();
    if (!whole) await syncPage();
    notice.value = label.slice(2) + "已删除";
  });
  if (removed) back();
}
async function toggleStatus() {
  if (
    selected.value.status === "active" &&
    !(await confirmAction(
      "停用配置？",
      "停用“" + selected.value.name + "”后，新会话将无法使用此配置。",
      "停用配置",
    ))
  )
    return;
  await submit(async () => {
    selected.value = await api(`/configs/${selected.value.id}`, "PATCH", {
      expected_version: selected.value.version,
      status: selected.value.status === "active" ? "inactive" : "active",
    });
    await load();
    notice.value =
      selected.value.status === "active"
        ? "配置已启用"
        : "配置已停用，已有会话保持原配置";
  });
}
async function importSkillFile(event: Event) {
  const input = event.target as HTMLInputElement,
    file = input.files?.[0];
  if (!file) return;
  await submit(async () => {
    const resource = await uploadMedia(file);
    const result = await api("/configs/imports", "POST", {
      bundle_ref: resource.id,
    });
    await load();
    importing.value = false;
    await openCreated(result.items[0].config_id);
    notice.value = "Skill ZIP 已导入为草稿，请校验并发布";
  });
  input.value = "";
}
onMounted(() =>
  act(async () => {
    await load();
    ready.value = true;
    await syncPage();
  }),
);
watch(
  () => [route.query.kind, detailId.value],
  () => {
    if (ready.value && route.path === "/configs") act(syncPage);
  },
);

function summary(item: any) {
  const doc = item.published_document;
  if (!item.published_version_id) return "";
  return (
    doc?.description ||
    doc?.persona ||
    doc?.model_id ||
    doc?.instructions?.slice(0, 100) ||
    (item.kind === "agent" ? "直接与模型对话" : kindLabel(item.kind))
  );
}
</script>
<template>
  <PageHeader
    v-if="!detailId"
    eyebrow="CAPABILITIES & CONFIGURATIONS"
    :title="isTools ? '工具与技能' : kindLabel(selectedKind)"
    :description="
      selectedKind === 'agent'
        ? '从直接对话开始，按需添加提示词与能力。'
        : '管理可复用的能力，发布后供 Agent 选择。'
    "
    ><template #actions
      ><div class="toolbar">
        <RouterLink
          v-if="selectedKind === 'agent' && can('test.manage')"
          class="button"
          to="/tests"
          ><AppIcon name="tests" />测试用例</RouterLink
        >
        <BaseButton @click="importing = !importing">导入配置包</BaseButton
        ><BaseButton
          class="primary"
          v-if="selectedKind !== 'workspace'"
          data-testid="create-config"
          :disabled="!ready || busy"
          @click="startCreate"
          ><AppIcon name="plus" />
          {{
            "新建 " +
            (selectedKind === "all" ? "配置" : kindLabel(selectedKind))
          }}</BaseButton
        >
      </div></template
    ></PageHeader
  >
  <div v-if="isTools && !detailId" class="section-tabs" aria-label="工具与技能">
    <BaseButton
      v-for="kind in ['tool', 'skill']"
      :key="kind"
      :class="{ active: selectedKind === kind }"
      :aria-pressed="selectedKind === kind"
      @click="router.push({ query: { kind } })"
    >
      <AppIcon :name="kind" />{{ kind === "tool" ? "工具" : "Skill" }}
    </BaseButton>
  </div>
  <BaseDrawer v-model="importing" :busy="busy" title="导入配置 / Skill"
    ><section class="form-stack">
      <div class="section-title">
        <label class="button secondary"
          >导入 Skill ZIP<input
            :disabled="busy"
            aria-label="Skill ZIP 文件"
            type="file"
            accept=".zip,application/zip"
            style="display: none"
            @change="importSkillFile"
        /></label>
      </div>
      <p class="hint">
        Skill ZIP 包含 SKILL.md，可附带
        references、examples、assets、tests/cases.json 和 iris.yaml
        声明工具依赖。文件在内存校验，脚本不会执行。
      </p>
      <p class="hint">
        格式：{ "configs": [{ "kind": "skill", "config_key": "...", "name":
        "...", "document": {...} }] }。Skill 的 instructions 对应 SKILL.md
        指令正文，resources 保存包内参考资料。
      </p>
      <label
        >配置包 JSON<JsonEditor v-model="importText" class="code" rows="7"
      /></label>
      <div>
        <BaseButton class="primary" :disabled="busy" @click="importBundle"
          >校验并导入草稿</BaseButton
        >
      </div>
    </section>
  </BaseDrawer>
  <section v-show="!detailId" class="panel resource-list">
    <div class="resource-tools">
      <label class="resource-search"
        ><AppIcon name="search" /><input
          type="search"
          v-model="query"
          aria-label="搜索配置"
          placeholder="搜索名称或标识…"
      /></label>
      <label class="check-label"
        ><input type="checkbox" v-model="showInactive" />显示停用配置</label
      >
      <small class="muted">共 {{ filtered.length }} 项</small>
    </div>
    <ResourceRow
      v-for="item in filtered"
      :key="item.id"
      :icon="item.kind"
      :title="item.name"
      :subtitle="item.config_key"
      :summary="summary(item)"
      :disabled="busy || !ready"
      @click="open(item.id)"
    >
      <StatusBadge
        :status="
          item.status === 'inactive'
            ? 'inactive'
            : item.published_version_id
              ? 'published'
              : 'draft'
        "
        >{{
          item.status === "inactive"
            ? "已停用"
            : item.published_version_id
              ? "已发布"
              : "未发布"
        }}</StatusBadge
      >
    </ResourceRow>
    <EmptyState
      v-if="!filtered.length"
      :title="query ? '没有匹配的配置' : '暂无此类配置'"
      :icon="selectedKind"
      ><BaseButton v-if="query" @click="query = ''"
        >清除搜索</BaseButton
      ></EmptyState
    >
  </section>
  <BaseModal
    v-model="creating"
    :title="'创建 ' + kindLabel(newKind)"
    :busy="busy"
  >
    <form v-if="creating" @submit.prevent="create" class="form-stack">
      <label
        >显示名称<input
          v-model="newName"
          autofocus
          placeholder="起一个业务同事能认出的名字"
          required
      /></label>
      <details class="creation-technical" :open="newKind !== 'agent'">
        <summary>配置类型与接入标识</summary>
        <div class="form-grid">
          <label
            >配置类型<BaseSelect v-model="newKind" aria-label="配置类型">
              <option
                v-for="[kind, label] in kinds.filter(
                  (x) => !['all', 'workspace'].includes(x[0]),
                )"
                :value="kind"
              >
                {{ label }}
              </option>
            </BaseSelect></label
          ><label
            >配置标识<input
              v-model="newKey"
              placeholder="例如 my-agent"
              required
              pattern="[A-Za-z0-9_.-]+"
          /></label>
        </div>
      </details>
      <p class="hint">
        接入标识和版本标记会自动生成；可以直接创建，之后再填写工作目标。
      </p>
      <div class="toolbar" style="justify-content: flex-end">
        <BaseButton type="button" :disabled="busy" @click="creating = false"
          >取消</BaseButton
        >
        <BaseButton
          type="submit"
          class="primary"
          data-testid="confirm-create-config"
          :disabled="busy"
          >创建 {{ kindLabel(newKind) }}</BaseButton
        >
      </div>
    </form>
  </BaseModal>
  <template v-if="detailId">
    <BackToList :label="kindLabel(selectedKind)" @click="back" />
    <section
      v-if="selected"
      class="panel resource-detail"
      :class="{ 'agent-detail': isAgent }"
    >
      <div>
        <div class="editor-top" ref="agentHeader" tabindex="-1">
          <div>
            <span v-if="!isAgent" class="eyebrow">{{
              kindLabel(selected.kind)
            }}</span>
            <h2>{{ selected.name }}</h2>
            <small class="muted">{{ detailStatus }}</small>
          </div>
          <div class="toolbar">
            <BaseButton
              v-if="selected.kind !== 'workspace' && can('config.publish')"
              type="button"
              class="small danger"
              :disabled="busy || dirty"
              @click="removeConfig(true)"
              >删除配置</BaseButton
            >
            <BaseButton
              v-if="!isAgent && selected.kind !== 'workspace'"
              class="small"
              :disabled="busy"
              @click="toggleStatus"
              >{{
                selected.status === "active" ? "停用配置" : "启用配置"
              }}</BaseButton><BaseButton
              v-if="!isAgent || version?.status === 'published'"
              class="small"
              :disabled="busy"
              @click="newDraft"
              >{{ isAgent ? "编辑内容" : "新建版本" }}</BaseButton
            >
            <template v-if="isAgent">
              <RouterLink
                v-if="
                  version?.status === 'published' &&
                  !viewingHistory &&
                  can('app.manage')
                "
                class="button"
                :to="{
                  path: '/api-debug',
                  query: { agent: selected.config_key },
                }"
                >API 调试</RouterLink
              >
              <template v-if="version?.status !== 'published'"
                ><BaseButton :disabled="busy || !!problem" @click="save"
                  >保存草稿</BaseButton
                ><BaseButton
                  class="primary"
                  :disabled="busy || !!problem"
                  @click="saveAndPublish"
                  >{{ busy ? "正在检查…" : "检查并发布" }}</BaseButton
                ></template
              ><BaseButton
                v-else-if="viewingHistory"
                @click="publish"
                :disabled="busy || !!problem"
                >将此版设为当前</BaseButton
              ><RouterLink
                v-else-if="canDebug()"
                class="button primary"
                :to="{
                  path: '/',
                  query: { agent: selected.config_key },
                }"
                >去工作台验证</RouterLink
              >
            </template>
          </div>
        </div>
        <details class="version-details" :open="!isAgent">
          <summary>
            版本记录与接入标识
            <span class="mono">{{ selected.config_key }}</span>
          </summary>
          <div class="toolbar" style="margin: 12px 0">
            <BaseButton
              v-if="isAgent"
              class="small"
              :disabled="busy"
              @click="toggleStatus"
              >{{
                selected.status === "active" ? "停用配置" : "启用配置"
              }}</BaseButton
            >
            <BaseSelect
              aria-label="配置版本"
              v-if="version"
              :disabled="busy"
              :value="version.id"
              @change="switchVersion"
            >
              <option v-for="v in selected.versions" :value="v.id">
                {{ v.version_key }} · {{ statusLabel(v.status) }}
              </option></BaseSelect
            ><span v-if="version" class="badge" :class="version.status">{{
              statusLabel(version.status)
            }}</span
            ><span v-if="version?.status === 'published'" class="hint"
              >发布内容不可直接修改</span
            >
            <BaseButton
              v-if="
                version &&
                version.id !== selected.published_version_id &&
                (version.status === 'draft' || can('config.publish'))
              "
              type="button"
              class="small danger"
              :disabled="busy || dirty"
              @click="removeConfig(false)"
              >{{
                version.status === "draft" ? "删除草稿" : "删除历史版本"
              }}</BaseButton
            >
          </div>
          <label v-if="!version" style="margin-bottom: 16px"
            >新版本号<input v-model="versionKey" placeholder="例如 1.1.0"
          /></label>
        </details>
        <div
          v-if="validation && (!isAgent || !validation.valid)"
          class="validation"
          :class="{ invalid: !validation.valid }"
        >
          <strong>{{ validation.valid ? "校验通过" : "校验未通过" }}</strong>
          <div v-for="e in validation.errors">
            {{ e.path }}：{{ e.message }}
          </div>
          <small v-if="!isAgent" class="mono"
            >{{ validation.digest?.slice(0, 20) }}…</small
          >
        </div>
        <p
          v-if="isAgent && validation?.warnings?.length && !dirty"
          class="hint"
        >
          模型能力提醒 · {{ gaps(validation.warnings) }}
        </p>
        <SkillTrials
          v-if="selected.kind === 'skill' && version?.status === 'published'"
          :key="version.id"
          :skill="selected"
          :version="version"
          :items="items"
        />
        <ConfigDocumentEditor
          :key="editorKey"
          :inert="busy"
          v-model:problem="problem"
          v-model:api-key="apiKey"
          :executors="executors"
          v-model="document"
          :kind="selected.kind"
          :agent-key="selected.config_key"
          :readonly="version?.status === 'published'"
          :references="items"
        />
        <p
          v-if="!isAgent && selected.kind !== 'model'"
          class="hint"
          style="margin: 9px 0 18px"
        >
          凭据仅填写 secret_ref。所有依赖配置需先发布。
        </p>
        <div v-if="isAgent" class="agent-end">
          <span>{{
            problem
              ? "请修正" + problem
              : dirty
                ? "修改尚未保存"
                : version?.status === "published"
                  ? "此版本已发布"
                  : "发布后新会话生效"
          }}</span>
          <BaseButton class="small" @click="goToActions"
            >{{
              version?.status === "published" ? "返回顶部" : "回到保存与发布"
            }}
            ↑</BaseButton
          >
        </div>
        <div v-else class="toolbar">
          <BaseButton
            v-if="
              selected.kind === 'model' &&
              version?.status !== 'published' &&
              (!version || dirty)
            "
            class="primary"
            :disabled="busy"
            @click="saveAndPublish"
            >保存并发布</BaseButton
          >
          <BaseButton
            v-if="version?.status !== 'published'"
            :class="{ primary: selected.kind !== 'model' }"
            :disabled="busy"
            @click="save"
            >保存草稿</BaseButton
          ><BaseButton
            v-if="version"
            :disabled="busy || dirty"
            @click="validate"
            >校验配置</BaseButton
          ><BaseButton
            v-if="version?.status === 'draft'"
            class="primary"
            :disabled="!validation?.valid || busy || dirty"
            @click="publish"
            >发布版本</BaseButton
          ><BaseButton
            v-if="
              version?.status === 'published' &&
              selected.published_version_id !== version.id
            "
            :disabled="busy"
            @click="publish"
            >设为当前版本</BaseButton
          ><BaseButton
            v-if="selected.kind === 'model' && version"
            :disabled="busy || dirty"
            @click="testConnection"
            >{{ busy ? "正在探测…" : "探测连接" }}</BaseButton
          >
        </div>
        <ConfigChecks
          v-if="
            version &&
            (selected.kind === 'tool' ||
              (selected.kind === 'model' &&
                !/asr|embedding|rerank/.test(version.document.provider)))
          "
          :key="version.id + version.digest"
          :kind="selected.kind"
          :id="selected.id"
          :version="version"
          :dirty="dirty"
        />
        <pre v-if="probe" class="detail-pre">{{ pretty(probe) }}</pre>
      </div>
    </section>
  </template>
</template>
