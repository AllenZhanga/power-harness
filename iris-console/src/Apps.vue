<script setup lang="ts">
import { useSubmission } from "./submission";
import { useResourcePage } from "./resourcePage";
import { confirmAction } from "./dialogs";
import { watch, ref, onMounted, computed } from "vue";
import { api, act, notice, pretty, statusLabel, time } from "./api";
const { busy, submit } = useSubmission();
const agents = ref<any[]>([]);
const initialScopes = pretty(["runs:read", "runs:write"]);
const initialQuota = pretty({ requests_per_minute: 120, max_queue: 50 });
const scopeOptions = [
  ["runs:read", "查看运行"],
  ["runs:write", "发起与取消运行"],
  ["tools:execute", "执行工具与回传结果"],
  ["actions:approve", "提交工具审批决定"],
  ["media:read", "读取附件"],
  ["media:write", "上传附件"],
  ["knowledge:read", "检索知识库"],
];
function readJson(text: string, fallback: any) {
  try {
    const value = JSON.parse(text);
    return Array.isArray(fallback)
      ? Array.isArray(value)
        ? value
        : fallback
      : value && !Array.isArray(value) && typeof value === "object"
        ? value
        : fallback;
  } catch {
    return fallback;
  }
}
const allowedValues = computed(() => readJson(allowed.value, []));
const scopeValues = computed(() => readJson(scopes.value, []));
const quotaValues = computed(() => readJson(quota.value, {}));
function toggleJson(
  field: "allowed" | "scopes",
  value: string,
  checked: boolean,
) {
  const target = field === "allowed" ? allowed : scopes;
  const current = JSON.parse(target.value);
  if (!Array.isArray(current)) throw Error("请先在完整 JSON 中修正数组格式");
  target.value = pretty(
    checked
      ? [...new Set([...current, value])]
      : current.filter((x: string) => x !== value),
  );
  if (field === "allowed" && !checked && !authorized(defaultAgent.value))
    defaultAgent.value = "";
}
function setQuota(key: string, value: string) {
  quota.value = pretty({ ...JSON.parse(quota.value), [key]: Number(value) });
}
const apps = ref<any[]>([]),
  selected = ref<any>(null),
  keys = ref<any[]>([]),
  creating = ref(false),
  name = ref(""),
  appKey = ref(""),
  allowed = ref("[]"),
  scopes = ref(initialScopes),
  defaultAgent = ref(""),
  quota = ref(initialQuota),
  reveal = ref(""),
  days = ref(90);
function authorized(key: string) {
  return allowedValues.value.includes("*") || allowedValues.value.includes(key);
}
const defaultOptions = computed(() =>
  agents.value.filter((agent) => authorized(agent.config_key)),
);
const extraRefs = computed(() =>
  allowedValues.value.filter(
    (key: string) =>
      key !== "*" && !agents.value.some((agent) => agent.config_key === key),
  ),
);
const signature = computed(() =>
  JSON.stringify([
    name.value,
    appKey.value,
    allowed.value,
    scopes.value,
    quota.value,
    defaultAgent.value,
  ]),
);
const saved = ref("");
const { id, isNew, inDetail, open, createPage, created, back } =
  useResourcePage(
    () =>
      inDetail.value &&
      (reveal.value !== "" ||
        (!!saved.value && saved.value !== signature.value)),
  );
async function load() {
  const [a, c] = await Promise.all([api("/apps"), api("/configs?kind=agent")]);
  apps.value = a.items;
  agents.value = c.items.filter(
    (x: any) =>
      x.kind === "agent" && x.status === "active" && x.published_version_id,
  );
}
const keyUse = ref("regular");
async function choose(a: any) {
  keyUse.value = "regular";
  selected.value = a;
  name.value = a.name;
  allowed.value = pretty(a.allowed_agents);
  scopes.value = pretty(a.scopes);
  defaultAgent.value = a.default_agent || "";
  quota.value = pretty(a.quota);
  saved.value = signature.value;
  creating.value = false;
  reveal.value = "";
  await loadKeys(a.id);
}
async function loadKeys(appId: string) {
  const result = await api(`/apps/${appId}/api-keys`);
  if (selected.value?.id === appId) keys.value = result.items;
}
function startCreate() {
  creating.value = true;
  selected.value = null;
  name.value = "";
  appKey.value = "";
  allowed.value = "[]";
  scopes.value = initialScopes;
  quota.value = initialQuota;
  defaultAgent.value = "";
  reveal.value = "";
  saved.value = signature.value;
}
async function save() {
  await submit(async () => {
    if (defaultAgent.value && !authorized(defaultAgent.value))
      throw Error("默认 Agent 必须在可调用范围内");
    const body: any = {
      name: name.value,
      default_agent: defaultAgent.value,
      allowed_agents: JSON.parse(allowed.value),
      scopes: JSON.parse(scopes.value),
      quota: JSON.parse(quota.value),
    };
    let a;
    if (creating.value) {
      body.app_key = appKey.value;
      a = await api("/apps", "POST", body);
    } else {
      body.expected_version = selected.value.version;
      body.status = selected.value.status;
      a = await api(`/apps/${selected.value.id}`, "PATCH", body);
    }
    await load();
    saved.value = signature.value;
    if (creating.value) await created(a.id);
    else await choose(a);
    notice.value = "应用授权已保存";
  });
}
async function changeApp(remove: boolean) {
  const app = selected.value;
  const inactive = app.status === "inactive";
  const label = remove ? "删除应用" : inactive ? "启用应用" : "停用应用";
  const message = remove
    ? "及其全部密钥将永久删除，无法恢复。"
    : inactive
      ? "的有效密钥将恢复访问。"
      : "的所有密钥将立即停止访问。";
  if (
    !(await confirmAction(
      label + "？",
      "“" + app.name + "”" + message,
      label,
      remove || !inactive,
    ))
  )
    return;
  let deleted = false;
  await submit(async () => {
    if (remove) {
      await api(`/apps/${app.id}?expected_version=${app.version}`, "DELETE");
      saved.value = "";
      selected.value = null;
      keys.value = [];
      deleted = true;
    } else {
      const { name, default_agent, allowed_agents, scopes, quota } = app;
      await choose(
        await api("/apps/" + app.id, "PATCH", {
          name,
          default_agent,
          allowed_agents,
          scopes,
          quota,
          expected_version: app.version,
          status: inactive ? "active" : "inactive",
        }),
      );
    }
    await load();
    notice.value = label + "成功";
  });
  if (deleted) back();
}
async function deleteKey(key: any) {
  if (
    !(await confirmAction(
      "删除密钥记录？",
      "将永久删除已撤销的 " + key.key_prefix + "… 的记录。",
      "删除记录",
    ))
  )
    return;
  await submit(async () => {
    await api("/api-keys/" + key.id, "DELETE");
    await loadKeys(selected.value.id);
    notice.value = "密钥记录已删除";
  });
}
async function issue() {
  await submit(async () => {
    const r = await api(`/apps/${selected.value.id}/api-keys`, "POST", {
      expires_in_days: days.value,
      scopes: selected.value.scopes.filter((scope: string) =>
        keyUse.value === "review"
          ? ["runs:read", "actions:approve"].includes(scope)
          : scope !== "actions:approve",
      ),
    });
    reveal.value = r.api_key;
    await loadKeys(selected.value.id);
    notice.value = "Key 已签发，完整内容仅展示本次，请及时保存";
  });
}
async function revoke(k: any) {
  if (
    !(await confirmAction(
      "撤销密钥？",
      "撤销 " + k.key_prefix + "… 后，使用这枚密钥的请求将失败。",
      "确认撤销",
    ))
  )
    return;
  await submit(async () => {
    await api(`/api-keys/${k.id}/revoke`, "POST");
    if (reveal.value.startsWith("iris_" + k.id + "_")) reveal.value = "";
    await loadKeys(selected.value.id);
    notice.value = "Key 已撤销，后续调用将被拒绝";
  });
}
async function rotate(k: any) {
  if (
    !(await confirmAction(
      "轮换密钥？",
      "轮换后 " + k.key_prefix + "… 将立即失效，请及时更新接入服务。",
      "确认轮换",
    ))
  )
    return;
  await submit(async () => {
    const out = await api(`/api-keys/${k.id}/rotate`, "POST");
    reveal.value = out.api_key;
    await loadKeys(selected.value.id);
    notice.value = "已生成新 Key 并撤销旧 Key，应用和会话归属保持不变";
  });
}
async function syncPage() {
  selected.value = null;
  creating.value = false;
  reveal.value = "";
  saved.value = "";
  keys.value = [];
  if (isNew.value) startCreate();
  else if (id.value) {
    const app = apps.value.find((a) => a.id === id.value);
    if (!app) throw Error("找不到该应用");
    await choose(app);
  }
}
onMounted(() =>
  act(async () => {
    await load();
    await syncPage();
  }),
);
watch([id, isNew], () => act(syncPage));
</script>
<template>
  <PageHeader
    v-if="!inDetail"
    eyebrow="APPLICATION ACCESS"
    title="应用与 API Key"
    description="按应用签发 API Key，配置 Agent 授权与调用配额。密钥仅供调用方后端持有。"
    ><template #actions
      ><BaseButton class="primary" @click="createPage"
        ><AppIcon name="plus" />新建应用</BaseButton
      ></template
    ></PageHeader
  >
  <section v-show="!inDetail" class="panel resource-list">
    <ResourceRow
      v-for="a in apps"
      :key="a.id"
      icon="apps"
      :title="a.name"
      :subtitle="a.app_key"
      :summary="
        '默认 Agent · ' +
        (agents.find((agent) => agent.config_key === a.default_agent)?.name ||
          a.default_agent ||
          '未指定')
      "
      @click="open(a.id)"
    >
      <StatusBadge :status="a.status">{{
        a.status === "active" ? "启用" : "停用"
      }}</StatusBadge>
    </ResourceRow>
    <EmptyState
      v-if="!apps.length"
      title="暂无接入应用"
      description="新建应用后即可配置授权和访问密钥。"
    />
  </section>
  <template v-if="inDetail">
    <BackToList label="应用" @click="back" />
    <section class="panel resource-detail" v-if="selected || creating">
      <form @submit.prevent="save" class="form-stack">
        <div class="editor-top">
          <div>
            <span class="eyebrow">APPLICATION SETTINGS</span>
            <h2 style="margin-top: 8px">
              {{ creating ? "新建接入应用" : selected.name }}
            </h2>
          </div>
          <div v-if="selected" class="toolbar">
            <StatusBadge :status="selected.status" />
            <span class="badge">{{ selected.environment }}</span>
            <template
              v-if="
                selected.id !== 'app_bootstrap' &&
                !selected.id.startsWith('app_tenant_')
              "
            >
              <BaseButton
                type="button"
                class="small"
                :disabled="busy || !!reveal || signature !== saved"
                @click="changeApp(false)"
                >{{
                  selected.status === "active" ? "停用应用" : "启用应用"
                }}</BaseButton
              >
              <BaseButton
                v-if="selected.status === 'inactive'"
                type="button"
                class="small danger"
                :disabled="busy || !!reveal || signature !== saved"
                @click="changeApp(true)"
                >删除应用</BaseButton
              >
            </template>
          </div>
        </div>
        <div class="form-grid">
          <label>应用名称<input v-model="name" required /></label
          ><label v-if="creating"
            >应用标识<input
              v-model="appKey"
              placeholder="例如 customer-service"
              required
          /></label>
        </div>
        <section>
          <h3>可调用的 Agent</h3>
          <p v-if="!agents.length" class="hint">暂无已启用且已发布的 Agent。</p>
          <div class="selection-grid">
            <label class="check-label"
              ><input
                type="checkbox"
                :checked="allowedValues.includes('*')"
                @change="
                  toggleJson(
                    'allowed',
                    '*',
                    ($event.target as HTMLInputElement).checked,
                  )
                "
              />全部 Agent</label
            ><label v-for="a in agents" :key="a.id" class="check-label"
              ><input
                type="checkbox"
                :checked="allowedValues.includes(a.config_key)"
                :disabled="allowedValues.includes('*')"
                @change="
                  toggleJson(
                    'allowed',
                    a.config_key,
                    ($event.target as HTMLInputElement).checked,
                  )
                "
              />{{ a.name }}</label
            >
            <label v-for="key in extraRefs" :key="key" class="check-label">
              <input
                type="checkbox"
                checked
                @change="toggleJson('allowed', key, false)"
              />
              {{ key }}（指定版本或不可用）
            </label>
          </div>
        </section>
        <section>
          <label
            >默认 Agent<BaseSelect
              v-model="defaultAgent"
              aria-label="默认 Agent"
              :disabled="!defaultOptions.length && !defaultAgent"
            >
              <option value="">未指定</option>
              <option
                v-if="
                  defaultAgent &&
                  !defaultOptions.some((a) => a.config_key === defaultAgent)
                "
                :value="defaultAgent"
                disabled
              >
                {{ defaultAgent }}（请核对授权或版本）
              </option>
              <option
                v-for="a in defaultOptions"
                :key="a.id"
                :value="a.config_key"
              >
                {{ a.name }}
              </option>
            </BaseSelect></label
          >
          <p class="hint">
            仅可选择已授权的 Agent。未指定时，调用方需在首轮请求中传入 Agent
            标识。
          </p>
        </section>
        <section>
          <h3>接口权限</h3>
          <div class="selection-grid">
            <label v-for="[key, label] in scopeOptions" class="check-label"
              ><input
                type="checkbox"
                :checked="scopeValues.includes(key)"
                @change="
                  toggleJson(
                    'scopes',
                    key,
                    ($event.target as HTMLInputElement).checked,
                  )
                "
              />{{ label }}</label
            >
          </div>
        </section>
        <div class="form-grid">
          <label
            >每分钟请求数<input
              type="number"
              min="1"
              :value="quotaValues.requests_per_minute"
              @input="
                setQuota(
                  'requests_per_minute',
                  ($event.target as HTMLInputElement).value,
                )
              " /></label
          ><label
            >队列上限<input
              type="number"
              min="1"
              :value="quotaValues.max_queue"
              @input="
                setQuota('max_queue', ($event.target as HTMLInputElement).value)
              "
          /></label>
        </div>
        <details>
          <summary>完整授权 JSON</summary>
          <p class="hint">自定义权限与扩展配额原样保留；表单只修改对应字段。</p>
          <label>允许的 Agent<JsonEditor v-model="allowed" rows="3" /></label
          ><label>权限 scopes<JsonEditor v-model="scopes" rows="3" /></label
          ><label>调用配额 JSON<JsonEditor v-model="quota" rows="3" /></label>
        </details>
        <div>
          <BaseButton :disabled="busy || !!reveal" class="primary">{{
            creating ? "创建应用" : "保存授权"
          }}</BaseButton>
        </div>
      </form>
      <template v-if="selected"
        ><hr class="divider" />
        <div class="section-title">
          <div>
            <span class="eyebrow">API KEYS</span>
            <h2>访问密钥</h2>
          </div>
          <div class="toolbar">
            <label v-if="selected.scopes.includes('actions:approve')"
              >密钥用途<BaseSelect v-model="keyUse" aria-label="密钥用途">
                <option value="regular">常规调用（不含审批）</option>
                <option
                  value="review"
                  :disabled="!selected.scopes.includes('runs:read')"
                >
                  后台审批与查看运行
                </option>
              </BaseSelect></label
            >
            <label style="width: 95px"
              >有效期（天）<input
                type="number"
                min="1"
                max="365"
                v-model.number="days" /></label
            ><BaseButton
              class="primary"
              :disabled="busy || !!reveal || selected.status !== 'active'"
              @click="issue"
              >签发 Key</BaseButton
            >
          </div>
        </div>
        <div v-if="reveal" class="key-reveal">
          <strong>请保存此 Key，离开后无法再次查看</strong
          ><code data-testid="revealed-key">{{ reveal }}</code>
          <div style="margin-top: 10px">
            <BaseButton class="small" @click="reveal = ''"
              >已保存，隐藏</BaseButton
            >
          </div>
        </div>
        <div class="table-scroll">
          <table>
            <thead>
              <tr>
                <th>标识</th>
                <th>状态</th>
                <th>最近使用</th>
                <th>到期</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="k in keys">
                <td class="mono">
                  {{ k.key_prefix }}…<small
                    v-if="k.scopes?.includes('actions:approve')"
                  >
                    · 可审批</small
                  >
                </td>
                <td>
                  <StatusBadge :status="k.status">{{
                    statusLabel(k.status)
                  }}</StatusBadge>
                </td>
                <td class="muted">
                  {{ k.last_used_at ? time(k.last_used_at) : "尚未使用" }}
                </td>
                <td class="muted">
                  {{ k.expires_at ? time(k.expires_at) : "未设置" }}
                </td>
                <td>
                  <div class="toolbar" v-if="k.status === 'active'">
                    <BaseButton
                      class="small"
                      :disabled="
                        busy || !!reveal || selected.status !== 'active'
                      "
                      @click="rotate(k)"
                      >轮换</BaseButton
                    ><BaseButton
                      class="small danger"
                      :disabled="busy"
                      @click="revoke(k)"
                      >撤销</BaseButton
                    >
                  </div>
                  <BaseButton
                    v-else-if="k.status === 'revoked'"
                    type="button"
                    class="small danger"
                    :disabled="busy"
                    @click="deleteKey(k)"
                    >删除记录</BaseButton
                  >
                  <span v-else class="muted">已失效</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p class="hint" style="margin-top: 15px">
          参与者 sender_id 由接入后端核验。Key
          决定应用授权，参与者参数不会扩大权限。
        </p></template
      >
    </section></template
  >
</template>
