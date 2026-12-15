<script setup lang="ts">
import { useSubmission } from "./submission";
import { useResourcePage } from "./resourcePage";
import { confirmAction } from "./dialogs";
import { watch, ref, computed, onMounted, onUnmounted } from "vue";
import {
  identity,
  api,
  act,
  csrf,
  ApiError,
  notice,
  pretty,
  authExpired,
} from "./api";
const { busy, submit } = useSubmission();
const initialForm = ref("");
const { id, open, back, canLeave } = useResourcePage(
  () =>
    (editing.value && JSON.stringify(form.value) !== initialForm.value) ||
    (importOpen.value &&
      (!!file.value ||
        scope.value !== pretty(replacing.value?.scope || {}) ||
        applicability.value !==
          (replacing.value?.guidance?.applicability || "") ||
        limitations.value !== (replacing.value?.guidance?.limitations || ""))),
);
async function cancelSettings() {
  if (!busy.value && (await canLeave())) editing.value = false;
}
async function cancelImport() {
  if (!busy.value && (await canLeave())) importOpen.value = false;
}
const reading = computed({
  get: () => !!source.value,
  set: () => {
    source.value = null;
  },
});
const libraries = ref<any[]>([]),
  models = ref<any[]>([]),
  apps = ref<any[]>([]),
  selected = ref<any>(null);
const creating = ref(false),
  editing = ref(false),
  docs = ref<any[]>([]);
const form = ref<any>({
  name: "",
  description: "",
  embedding_model: "",
  rerank_model: "",
  app_ids: [],
  tenant_id: identity.value.tenant_id,
  environment: identity.value.environment,
  options: {},
});
const file = ref<File | null>(null),
  fileInput = ref<HTMLInputElement | null>(null),
  replacing = ref<any>(null),
  applicability = ref(""),
  limitations = ref(""),
  scope = ref("{}");
const query = ref(""),
  mode = ref("hybrid"),
  useRerank = ref(true),
  attributes = ref("{}"),
  result = ref<any>(null),
  source = ref<any>(null);
const embeddingModels = computed(() =>
  models.value.filter((m) => m.model_type === "embedding"),
);
const rerankModels = computed(() =>
  models.value.filter((m) => m.model_type === "rerank"),
);
const stage = (s: string) =>
  ({
    queued: "排队中",
    indexing: "正在建立索引",
    ready: "可检索",
    failed: "导入失败",
  })[s] ||
  s ||
  "待导入";
function position(location: any) {
  if (location.type === "excel")
    return `${location.sheet} · 第${location.row}行`;
  if (location.type === "csv") return `第${location.record}条记录`;
  if (location.type === "pdf") return `第${location.page}页`;
  return location.paragraph
    ? `第${location.paragraph}段`
    : location.block
      ? `第${location.block}块`
      : `字符${location.start_char}–${location.end_char}`;
}
let timer: ReturnType<typeof setInterval> | undefined;
async function load() {
  const [k, m, a] = await Promise.all([
    api("/knowledge"),
    api("/configs?kind=model"),
    api("/apps"),
  ]);
  libraries.value = k.items;
  models.value = m.items.filter(
    (x: any) => x.status === "active" && x.published_version_id,
  );
  apps.value = a.items;
}
async function documents() {
  const id = selected.value?.id;
  if (!id) return;
  const response = await api(`/knowledge/${id}/documents`);
  if (selected.value?.id === id) docs.value = response.items;
}
async function choose(kb: any) {
  selected.value = kb;
  creating.value = false;
  editing.value = false;
  result.value = null;
  source.value = null;
  replacing.value = null;
  mode.value = kb.options.mode || "hybrid";
  await documents();
}
function create() {
  creating.value = true;
  selected.value = null;
  docs.value = [];
  result.value = null;
  form.value = {
    name: "",
    description: "",
    embedding_model: embeddingModels.value[0]?.config_key || "",
    rerank_model: "",
    app_ids: [],
    tenant_id: identity.value.tenant_id,
    environment: identity.value.environment,
    options: {},
  };
  initialForm.value = JSON.stringify(form.value);
  editing.value = true;
}
async function save() {
  await submit(async () => {
    const body = {
      ...form.value,
      options: Object.fromEntries(
        Object.entries(form.value.options).filter(
          ([, value]) => value !== "" && value !== undefined,
        ),
      ),
    };
    if (!creating.value) {
      delete body.embedding_model;
      body.expected_version = selected.value.version;
    }
    const kb = await api(
      creating.value ? "/knowledge" : `/knowledge/${selected.value.id}`,
      creating.value ? "POST" : "PATCH",
      body,
    );
    await load();
    editing.value = false;
    if (creating.value) await open(kb.id);
    else await choose(kb);
    notice.value = "知识库已保存，可以导入资料";
  });
}
async function upload() {
  if (!file.value || !selected.value) return;
  await submit(async () => {
    const parsed = JSON.parse(scope.value);
    const body = new FormData();
    body.append("file", file.value!);
    body.append("scope", JSON.stringify(parsed));
    body.append("applicability", applicability.value.trim());
    body.append("limitations", limitations.value.trim());
    if (replacing.value) {
      body.append("document_id", replacing.value.id);
      body.append("expected_version", String(replacing.value.version));
    }
    const res = await fetch(
      `/admin/v1/knowledge/${selected.value.id}/documents`,
      {
        method: "POST",
        credentials: "same-origin",
        headers: {
          "X-CSRF-Token": csrf.value,
          "Idempotency-Key": crypto.randomUUID(),
        },
        body,
      },
    );
    const data = await res.json();
    if (res.status === 401) authExpired.value = true;
    if (!res.ok)
      throw new ApiError(
        res.status,
        data.error?.code,
        data.error?.message || "上传失败",
      );
    file.value = null;
    if (fileInput.value) fileInput.value.value = "";
    resetImport();
    await documents();
    importOpen.value = false;
    notice.value = "文件已上传，可在文档列表查看索引进度";
  });
}
async function reindex(doc: any) {
  await submit(async () => {
    await api(
      `/knowledge/${selected.value.id}/documents/${doc.id}/reindex`,
      "POST",
      { expected_version: doc.version },
    );
    await documents();
  });
}
function replace(doc: any) {
  importOpen.value = true;
  replacing.value = doc;
  scope.value = pretty(doc.scope || {});
  applicability.value = doc.guidance?.applicability || "";
  limitations.value = doc.guidance?.limitations || "";
}
async function removeBase() {
  if (
    !(await confirmAction(
      "删除知识库？",
      `将删除“${selected.value.name}”及全部文档。已绑定的 Agent 需要先解绑。`,
      "确认删除",
    ))
  )
    return;
  let removed = false;
  await submit(async () => {
    await api(
      `/knowledge/${selected.value.id}?expected_version=${selected.value.version}`,
      "DELETE",
    );
    selected.value = null;
    docs.value = [];
    result.value = null;
    removed = true;
    await load();
  });
  if (removed) back();
}
async function remove(doc: any) {
  if (
    !(await confirmAction(
      "删除文档？",
      `“${doc.title}”会立即退出检索。`,
      "确认删除",
    ))
  )
    return;
  await submit(async () => {
    await api(
      `/knowledge/${selected.value.id}/documents/${doc.id}?expected_version=${doc.version}`,
      "DELETE",
    );
    await documents();
  });
}
async function search() {
  source.value = null;
  await submit(async () => {
    result.value = await api("/knowledge/search", "POST", {
      knowledge_ids: [selected.value.id],
      query: query.value,
      mode: mode.value,
      rerank: useRerank.value,
      execution_context: JSON.parse(attributes.value),
    });
  });
}
async function read(chunk: string) {
  await submit(async () => {
    source.value = await api("/knowledge/read", "POST", {
      knowledge_ids: [selected.value.id],
      chunk_id: chunk,
      before: 1,
      after: 1,
      execution_context: JSON.parse(attributes.value),
    });
  });
}
function resetImport() {
  applicability.value = "";
  limitations.value = "";
  replacing.value = null;
  file.value = null;
  scope.value = "{}";
}

async function syncPage() {
  selected.value = null;
  editing.value = creating.value = false;
  docs.value = [];
  source.value = result.value = null;
  importOpen.value = false;
  resetImport();
  query.value = "";
  attributes.value = "{}";
  detailTab.value = "documents";
  if (!id.value) return;
  const kb = libraries.value.find((k) => k.id === id.value);
  if (!kb) throw Error("找不到该知识库");
  await choose(kb);
}
watch(id, () => act(syncPage));
onMounted(() => {
  act(async () => {
    await load();
    await syncPage();
  });
  timer = setInterval(() => {
    if (
      docs.value.some((d) => ["queued", "indexing"].includes(d.import_status))
    )
      documents().catch(() => {});
  }, 2000);
});
onUnmounted(() => clearInterval(timer));
const detailTab = ref("documents");
const importOpen = ref(false);
watch(importOpen, (v) => {
  if (!v) resetImport();
});
function settings() {
  const kb = selected.value;
  form.value = {
    name: kb.name,
    description: kb.description,
    embedding_model: kb.embedding_model._config_key,
    rerank_model: kb.rerank_model?._config_key || "",
    app_ids: [...(kb.app_ids || [])],
    options: { ...kb.options },
  };
  initialForm.value = JSON.stringify(form.value);
  editing.value = true;
}
</script>
<template>
  <PageHeader
    v-if="!id"
    eyebrow="KNOWLEDGE"
    title="知识库"
    description="管理资料，验证检索效果，再按需绑定给 Agent。"
    ><template #actions
      ><BaseButton class="primary" @click="create"
        >新建知识库</BaseButton
      ></template
    ></PageHeader
  >
  <section v-show="!id" class="panel resource-list">
    <ResourceRow
      class="knowledge-entry"
      v-for="kb in libraries"
      :key="kb.id"
      icon="knowledge"
      :title="kb.name"
      :subtitle="kb.embedding_model.model_id"
      :summary="kb.description || '暂无说明'"
      @click="open(kb.id)"
    >
      <span class="badge">{{
        kb.rerank_model ? "已启用重排" : "未启用重排"
      }}</span>
    </ResourceRow>
    <EmptyState
      v-if="!libraries.length"
      icon="knowledge"
      title="暂无知识库"
      description="配置 Embedding 模型后即可创建知识库。"
      ><RouterLink class="text-link" to="/configs?kind=model"
        >配置模型</RouterLink
      ></EmptyState
    >
  </section>
  <BackToList v-if="id" label="知识库" @click="back" />
  <BaseDrawer
    :model-value="editing"
    @update:model-value="cancelSettings"
    :busy="busy"
    :title="creating ? '新建知识库' : '知识库设置'"
  >
    <section class="form-stack">
      <label
        >名称<input v-model="form.name" aria-label="知识库名称" maxlength="128"
      /></label>
      <label
        >资料说明<textarea
          v-model="form.description"
          rows="2"
          placeholder="说明资料覆盖的产品、业务和适用范围。模型可看到这段说明。"
        />
      </label>
      <div class="form-grid">
        <label
          >Embedding 模型<BaseSelect
            v-model="form.embedding_model"
            :disabled="!creating"
            aria-label="Embedding 模型"
          >
            <option value="">请选择</option>
            <option
              v-for="m in embeddingModels"
              :key="m.id"
              :value="m.config_key"
            >
              {{ m.name }}
            </option>
          </BaseSelect></label
        >
        <label
          >rerank 模型<BaseSelect
            v-model="form.rerank_model"
            aria-label="rerank 模型"
          >
            <option value="">暂不使用</option>
            <option v-for="m in rerankModels" :key="m.id" :value="m.config_key">
              {{ m.name }}
            </option>
          </BaseSelect></label
        >
      </div>
      <p class="hint">
        两类模型独立配置。Embedding
        固定到创建时的已发布版本；切换需要新建知识库重新导入。rerank
        可随时更换。
      </p>
      <p v-if="!embeddingModels.length" class="error">
        尚未配置已发布的 Embedding 模型。<RouterLink to="/configs?kind=model"
          >前往配置</RouterLink
        >
      </p>
      <details>
        <summary>检索调优与访问范围</summary>
        <div class="form-grid">
          <label
            >分段长度（字符）<input
              v-model.number="form.options.chunk_size"
              type="number"
              placeholder="1200"
              min="300"
              max="4000"
          /></label>
          <label
            >分段重叠<input
              v-model.number="form.options.chunk_overlap"
              type="number"
              placeholder="120"
              min="0"
          /></label>
          <label
            >候选数量<input
              v-model.number="form.options.candidates"
              type="number"
              placeholder="40"
              min="1"
              max="100"
          /></label>
          <label
            >默认返回数量<input
              v-model.number="form.options.top_k"
              type="number"
              placeholder="5"
              min="1"
              max="20"
          /></label>
        </div>
        <div class="form-grid">
          <label
            >默认检索方式<BaseSelect
              :value="form.options.mode || 'hybrid'"
              @change="
                form.options.mode = ($event.target as HTMLSelectElement).value
              "
            >
              <option value="hybrid">混合检索</option>
              <option value="keyword">关键词检索</option>
              <option value="semantic">语义检索</option>
            </BaseSelect></label
          >
          <label
            >最低 rerank 分数（可选）<input
              v-model.number="form.options.min_rerank_score"
              type="number"
              step="0.001"
              placeholder="留空不设阈值"
          /></label>
        </div>
        <p class="hint">
          更改分段参数后，对已有文档执行“重建索引”才会生效。rerank阈值需按实际模型和样本选择，不同模型分数不可直接比较。
        </p>
        <p class="hint" v-if="creating">
          归属 {{ identity.tenant_name }} · {{ identity.environment }}
        </p>
        <label
          >允许的应用<BaseSelect
            v-model="form.app_ids"
            multiple
            aria-label="知识库允许的应用"
          >
            <option v-for="a in apps" :key="a.id" :value="a.id">
              {{ a.name }}
            </option>
          </BaseSelect></label
        >
        <p class="hint">
          不选择应用表示同租户、同环境共享，仍需 Agent
          绑定授权。文档可以进一步按受信上下文限制可见范围。
        </p>
      </details>
      <div>
        <BaseButton
          class="primary"
          :disabled="busy || !form.name || !form.embedding_model"
          @click="save"
          >保存知识库</BaseButton
        ><BaseButton :disabled="busy" @click="cancelSettings">取消</BaseButton>
      </div>
    </section>
  </BaseDrawer>
  <div v-if="selected" class="knowledge-detail">
    <section class="panel">
      <div class="knowledge-heading">
        <div>
          <h2>{{ selected.name }}</h2>
          <p>{{ selected.description }}</p>
        </div>
        <div>
          <BaseButton :disabled="busy" @click="settings">设置</BaseButton
          ><BaseButton variant="danger" :disabled="busy" @click="removeBase"
            >删除知识库</BaseButton
          >
        </div>
      </div>
      <p class="hint">
        Embedding：{{ selected.embedding_model.model_id }} · rerank：{{
          selected.rerank_model?.model_id || "未启用"
        }}
      </p>
    </section>
    <div class="tabs" role="tablist" aria-label="知识库内容">
      <BaseButton
        role="tab"
        :aria-selected="detailTab === 'documents'"
        :class="{ active: detailTab === 'documents' }"
        @click="detailTab = 'documents'"
        >文档</BaseButton
      ><BaseButton
        role="tab"
        :aria-selected="detailTab === 'search'"
        :class="{ active: detailTab === 'search' }"
        @click="detailTab = 'search'"
        >检索调试</BaseButton
      >
    </div>
    <section v-show="detailTab === 'documents'" class="panel form-stack">
      <div class="section-title" style="margin: 0">
        <h3>文档 · {{ docs.length }}</h3>
        <BaseButton
          variant="primary"
          :disabled="busy"
          @click="importOpen = true"
          ><AppIcon name="upload" />导入资料</BaseButton
        >
      </div>
      <div class="knowledge-table">
        <table>
          <thead>
            <tr>
              <th>文档</th>
              <th>导入状态</th>
              <th>分段进度</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="d in docs" :key="d.id">
              <td data-label="文档">
                {{ d.title
                }}<small
                  v-if="d.active_revision_id && d.import_status !== 'ready'"
                  >旧版本仍可检索</small
                >
                <small v-if="d.guidance?.applicability"
                  >适用范围 · {{ d.guidance.applicability }}</small
                >
                <small v-if="d.guidance?.limitations"
                  >使用限制 · {{ d.guidance.limitations }}</small
                >
                <p v-if="d.error" class="error">{{ d.error.message }}</p>
              </td>
              <td data-label="导入状态">
                {{ stage(d.import_status) }}
              </td>
              <td data-label="分段进度">
                {{ d.indexed_chunks || 0 }} / {{ d.chunk_count || 0 }}
              </td>
              <td>
                <div class="document-actions">
                  <BaseButton class="small" :disabled="busy" @click="replace(d)"
                    >替换</BaseButton
                  ><BaseButton
                    class="small"
                    :disabled="['queued', 'indexing'].includes(d.import_status)"
                    @click="reindex(d)"
                    >重建索引</BaseButton
                  ><BaseButton class="small" @click="remove(d)"
                    >删除</BaseButton
                  >
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="!docs.length" class="hint">还没有导入文档。</p>
      <BaseDrawer
        :model-value="importOpen"
        @update:model-value="cancelImport"
        :title="replacing ? '替换文档' : '导入资料'"
        :busy="busy"
      >
        <div class="form-stack">
          <p class="hint">
            支持 PDF、Word、Markdown、TXT、CSV、Excel（XLS /
            XLSX），单文件10MB。表格第一条非空行作为表头，保留工作表和行号；不执行公式或宏。扫描件需要先进行
            OCR。
          </p>
          <p v-if="replacing">
            正在替换：{{ replacing.title }}
            <BaseButton class="small" @click="cancelImport"
              >取消替换</BaseButton
            >
          </p>
          <input
            ref="fileInput"
            type="file"
            aria-label="导入知识文档"
            accept=".pdf,.doc,.docx,.md,.txt,.csv,.xls,.xlsx"
            @change="
              file = ($event.target as HTMLInputElement).files?.[0] || null
            "
          />
          <label
            >适用范围（可选）<input
              v-model="applicability"
              maxlength="500"
              placeholder="例如适用的产品型号、地区或版本"
          /></label>
          <label
            >使用限制（可选）<textarea
              v-model="limitations"
              rows="2"
              maxlength="500"
              placeholder="这份资料未覆盖哪些情况或无法支持哪些判断？"
            />
          </label>
          <p class="hint">
            以上说明随本版资料一起返回给模型和调用方，不改变访问权限。
          </p>
          <details>
            <summary>文档可见范围（可选）</summary>
            <label
              >受信属性 JSON<textarea
                v-model="scope"
                rows="3"
                placeholder='例如 {"site_id":"A"}'
              />
            </label>
            <p class="hint">
              每项必须与调用方 execution_context
              中的平台已验证属性一致。留空对象表示知识库内共享。
            </p>
          </details>
          <BaseButton
            class="primary"
            :disabled="busy || !file"
            @click="upload"
            >{{ replacing ? "上传新版本" : "上传并建立索引" }}</BaseButton
          >
        </div>
      </BaseDrawer>
    </section>
    <section v-show="detailTab === 'search'" class="panel form-stack">
      <h3>检索调试</h3>
      <p class="hint">
        这里与 Agent 工具、外部 API
        使用相同的检索服务，返回原文证据。回答质量可在绑定知识库后到工作台验证。
      </p>
      <label
        >查询内容<textarea v-model="query" aria-label="知识库查询" rows="2" />
      </label>
      <div class="form-grid">
        <label
          >检索方式<BaseSelect v-model="mode" aria-label="检索方式">
            <option value="hybrid">混合检索</option>
            <option value="keyword">关键词检索</option>
            <option value="semantic">语义检索</option>
          </BaseSelect></label
        ><label class="check-label"
          ><input
            v-model="useRerank"
            type="checkbox"
            :disabled="!selected.rerank_model"
          />使用已配置的 rerank</label
        >
      </div>
      <details>
        <summary>模拟受信上下文</summary>
        <textarea v-model="attributes" aria-label="检索受信上下文" rows="3" />
      </details>
      <BaseButton
        class="primary"
        :disabled="busy || !query.trim()"
        @click="search"
        >检索</BaseButton
      >
      <p v-if="result && !result.matched" role="status">
        没有找到当前范围内的资料。
      </p>
      <article
        v-for="hit in result?.matches || []"
        :key="hit.chunk_id"
        class="knowledge-hit"
      >
        <strong>{{ hit.title }}</strong><small
          >{{ position(hit.location) }} · 版本
          {{ hit.revision_id.slice(-8) }}</small
        >
        <p v-if="hit.guidance?.applicability">
          适用范围 · {{ hit.guidance.applicability }}
        </p>
        <p v-if="hit.guidance?.limitations">
          使用限制 · {{ hit.guidance.limitations }}
        </p>
        <pre>{{ hit.content }}</pre>
        <p class="hint">
          <span v-for="(detail, route) in hit.retrieval" :key="route"
            >{{ route }} #{{ (detail as any).rank }} ·
          </span>
          融合分数 {{ hit.fusion_score.toFixed(4)
          }}<span v-if="hit.rerank_score !== undefined">
            · rerank {{ hit.rerank_score.toFixed(4) }}</span
          >
        </p>
        <BaseButton class="small" @click="read(hit.chunk_id)"
          >回读原文与相邻内容</BaseButton
        >
      </article>
      <details v-if="result">
        <summary>检索诊断与原始 JSON</summary>
        <pre>{{ pretty(result) }}</pre>
      </details>
      <BaseDrawer v-model="reading" title="原文回读" wide
        ><div v-if="source" class="knowledge-source">
          <h4>原文回读 · {{ source.filename }}</h4>
          <p class="hint">
            {{
              source.complete ? "已读当前文档版本的全部分段" : "当前为局部原文"
            }}
            · 共 {{ source.total_chunks }} 段
          </p>
          <p v-if="source.guidance?.applicability">
            适用范围 · {{ source.guidance.applicability }}
          </p>
          <p v-if="source.guidance?.limitations">
            使用限制 · {{ source.guidance.limitations }}
          </p>
          <article v-for="c in source.chunks" :key="c.chunk_id">
            <small>{{ position(c.location) }}</small>
            <pre>{{ c.content }}</pre>
          </article>
        </div></BaseDrawer
      >
    </section>
  </div>
</template>
<style scoped>
.knowledge-detail {
  display: grid;
  gap: 18px;
  min-width: 0;
}
.knowledge-hit small,
td small {
  display: block;
  color: #66758e;
  margin-top: 5px;
}
.knowledge-heading {
  flex-wrap: wrap;
  overflow-wrap: anywhere;
  display: flex;
  justify-content: space-between;
  gap: 16px;
}
.knowledge-heading > div:last-child,
.document-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.knowledge-table {
  overflow: auto;
}
.knowledge-hit,
.knowledge-source {
  padding: 14px;
  border: 1px solid #dfe6ef;
  border-radius: 8px;
}
.knowledge-hit pre,
.knowledge-source pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font: inherit;
}
.knowledge-detail details pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  max-height: 500px;
  overflow: auto;
}
.knowledge-source article + article {
  border-top: 1px solid #dfe6ef;
  padding-top: 12px;
}
@media (max-width: 640px) {
  .knowledge-table :is(table, tbody, tr, td) {
    display: block;
    overflow-wrap: anywhere;
  }
  .knowledge-table thead {
    position: absolute;
    clip-path: inset(50%);
    width: 1px;
    height: 1px;
    overflow: hidden;
  }
  .knowledge-table tr {
    border-top: 1px solid var(--line);
    padding-block: 12px;
  }
  .knowledge-table td {
    padding: 4px 0;
    border: 0;
    font-size: 14px;
  }
  .knowledge-table td[data-label]::before {
    content: attr(data-label);
    color: var(--muted);
    margin-right: 12px;
    font-size: 12px;
  }
  .document-actions button {
    flex: auto;
  }
}
</style>
