<script setup lang="ts">
import { computed, ref, onMounted } from "vue";
import { identity, api, act, can, notice, time, pretty } from "./api";
import { useSubmission } from "./submission";
const { busy, submit } = useSubmission();
import QuotaUsage from "./QuotaUsage.vue";
const user = identity.value;
const usage = ref<any>(null);
const labels: Record<string, string> = {
  tenant: "空间与用量",
  member: "成员",
  role: "角色与权限",
  usage: "本空间用量",
  audit: "操作审计",
};
const tabs = Object.keys(labels).filter((k) =>
  k === "tenant"
    ? user.actor === "root"
    : k === "usage"
      ? user.actor !== "root" && can("audit.read")
      : k === "audit"
        ? can("audit.read")
        : can("*"),
);
const tab = ref(tabs[0]);
const directory = ref<any>({
    members: [],
    entries: [],
    roles: {},
    permissions: [],
  }),
  tenants = ref<any[]>([]),
  logs = ref<any[]>([]);
const entries = (kind: string) =>
  directory.value.entries.filter((r: any) => r.kind === kind);
const roleLabels: Record<string, string> = {
  tenant_admin: "租户管理员",
  developer: "开发者",
  knowledge_manager: "知识管理员",
  operator: "运营人员",
  auditor: "审计员",
  member: "普通成员",
};
const roles = computed(() => [
  ...Object.keys(directory.value.roles),
  ...entries("role").map((r: any) => r.code),
]);
const form = ref<any>({}),
  open = ref(false),
  editing = ref(false),
  attrs = ref("{}"),
  extra = ref("");
const rows = computed<any[]>(() =>
  tab.value === "tenant"
    ? tenants.value
    : tab.value === "member"
      ? directory.value.members
      : entries(tab.value),
);
async function load() {
  if (can("*")) directory.value = await api("/iam/directory");
  if (user.actor === "root") tenants.value = (await api("/iam/tenants")).items;
  if (user.actor !== "root" && can("audit.read"))
    usage.value = await api("/iam/usage");
  if (can("audit.read")) logs.value = (await api("/iam/audit")).items;
}
onMounted(() => act(load));
function edit(row?: any) {
  editing.value = !!row;
  form.value = {
    username: "",
    name: "",
    code: "",
    display_name: "",
    environment: "default",
    roles: [],
    department: "",
    groups: [],
    grants: [],
    rpm: 120,
    monthly_token_limit: 0,
    monthly_cost_limit: 0,
    price_per_million: 0,
    storage_limit_bytes: 0,
    ...JSON.parse(JSON.stringify(row || {})),
    parent: row?.parent_code || "",
    enabled: row ? !!row.enabled : true,
    password: "",
  };
  attrs.value = pretty(row?.attributes || {});
  extra.value =
    tab.value === "role"
      ? form.value.grants.filter((x: string) => x.includes(":")).join("\n")
      : "";
  open.value = true;
}
async function save() {
  await submit(async () => {
    const f = { ...form.value };
    if (tab.value === "member") {
      f.attributes = JSON.parse(attrs.value);
      await api("/iam/members", "POST", f);
    } else {
      f.kind = tab.value;
      if (f.kind === "role")
        f.grants = [
          ...f.grants.filter((g: string) => !g.includes(":")),
          ...extra.value.split(/\s+/).filter(Boolean),
        ];
      await api("/iam/entries", "POST", f);
    }
    form.value.password = "";
    open.value = false;
    notice.value = "已保存";
    await load();
  });
}
</script>
<template>
  <PageHeader
    eyebrow="IDENTITY & ACCESS"
    title="成员与权限"
    :description="
      user.tenant_name + ' · ' + user.environment + ' · ' + user.edition
    "
  >
    <template #actions
      ><BaseButton @click="act(load)">刷新</BaseButton
      ><BaseButton
        variant="primary"
        v-if="tab !== 'audit' && tab !== 'usage' && tab !== 'tenant'"
        @click="edit()"
        >新建{{ tab === "role" ? "角色" : labels[tab] }}</BaseButton
      ></template
    >
  </PageHeader>
  <div class="tabs">
    <button
      v-for="k in tabs"
      :key="k"
      :class="{ active: tab === k }"
      @click="tab = k"
    >
      {{ labels[k] }}
    </button>
  </div>
  <section class="panel form-stack">
    <template v-if="tab === 'usage'">
      <template v-if="usage">
        <h3>
          {{ usage.name }} ·
          {{ usage.rpm ? usage.rpm + " 次运行/分钟" : "不限频" }}
        </h3>
        <QuotaUsage :tenant="usage" />
        <p class="hint">
          Token 和费用按 UTC
          自然月统计，按平台单价计入预算。文件存储按当前占用统计。配额由平台管理员调整。
        </p>
      </template>
    </template>
    <template v-else-if="tab === 'audit'">
      <div class="scroll">
        <table>
          <thead>
            <tr>
              <th>时间</th>
              <th>操作人</th>
              <th>操作</th>
              <th>对象</th>
              <th>状态码</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in logs" :key="r.id">
              <td>{{ time(r.created_at) }}</td>
              <td>{{ r.actor }}</td>
              <td>{{ r.operation }}</td>
              <td>{{ r.resource }}</td>
              <td>{{ r.status }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <BaseButton
        v-if="logs.length === 100"
        @click="
          act(async () => {
            logs = (await api('/iam/audit?before=' + logs[99].id)).items;
          })
        "
        >更早记录</BaseButton
      >
    </template>
    <template v-else>
      <p class="hint" v-if="tab === 'tenant'">
        当前运行 PowerHarness Community Edition（单租户模式）。多租户隔离、组织架构
        RBAC、OIDC 单点登录与商业配额管控由 PowerHarness Enterprise 提供。
      </p>
      <p class="hint" v-if="tab === 'member'">
        修改成员角色或停用账号后，原登录会话将失效。
      </p>
      <template v-if="tab === 'role'">
        <h3>预置角色</h3>
        <div
          class="iam-row"
          v-for="(grants, key) in directory.roles"
          :key="key"
        >
          <strong
            >{{ roleLabels[key] }}<small>{{ key }}</small></strong
          >
          <div>
            {{
              key === "tenant_admin" ? "当前租户全部权限" : grants.join(" · ")
            }}
          </div>
        </div>
        <h3>自定义角色</h3>
      </template>
      <p v-if="!rows.length" class="muted">暂无记录</p>
      <div class="iam-row" v-for="r in rows" :key="r.id || r.code">
        <strong
          >{{ r.name || r.display_name
          }}<small>{{ r.username || r.code }}</small></strong
        >
        <div v-if="tab === 'tenant'">
          {{ r.environment }} · {{ r.rpm ? r.rpm + " 次/分钟" : "不限频" }} ·
          {{ r.enabled ? "正常" : "已停用" }}
          <QuotaUsage :tenant="r" />
        </div>
        <div v-else-if="tab === 'member'">
          {{ r.enabled ? "正常" : "已停用" }} ·
          {{
            r.roles.map((k: string) => roleLabels[k] || k).join("、") ||
            "无直属角色"
          }}<small>{{ r.id }}</small>
        </div>
        <div v-else>
          {{ r.grants.join(" · ") || "未授权" }}
        </div>
        <BaseButton v-if="tab !== 'tenant'" size="small" @click="edit(r)">编辑</BaseButton>
      </div>
    </template>
  </section>
  <BaseDrawer
    v-model="open"
    :title="(editing ? '编辑' : '新建') + labels[tab]"
    :busy="busy"
  >
    <form class="form-stack" @submit.prevent="save">
      <template v-if="tab !== 'member'">
        <label
          >唯一标识<input
            required
            v-model.trim="form.code"
            :readonly="editing"
            maxlength="64"
        /></label>
        <label
          >名称<input required v-model.trim="form.name"
        /></label>
      </template>
      <template v-if="tab === 'member'">
        <label
          >账号<input
            v-model.trim="form.username"
            autocomplete="off"
            required
            :readonly="editing"
        /></label>
        <label
          >姓名<input v-model.trim="form.display_name" required
        /></label>
        <label
          >本地密码<input
            v-model="form.password"
            type="password"
            autocomplete="new-password"
            minlength="12"
            maxlength="256"
            :required="!editing"
            :placeholder="editing ? '留空保留现有密码' : '至少 12 位'"
        /></label>
      </template>
      <label v-if="editing && tab === 'member'" class="check-label"
        ><input type="checkbox" v-model="form.enabled" />启用</label
      >
      <template v-if="tab === 'member'">
        <label
          >数据范围属性（JSON 对象）<textarea
            rows="4"
            v-model="attrs"
            spellcheck="false"
          />
        </label>
      </template>
      <template v-if="tab === 'member'">
        <strong>授权角色</strong>
        <label class="check-label" v-for="r in roles" :key="r"
          ><input
            type="checkbox"
            :value="r"
            v-model="form.roles"
          />{{ roleLabels[r] || r }}</label
        >
      </template>
      <template v-if="tab === 'role'">
        <strong>全局授权（仅当前租户）</strong>
        <label
          class="check-label"
          v-for="grant in directory.permissions"
          :key="grant"
          ><input type="checkbox" v-model="form.grants" :value="grant" />{{
            grant
          }}</label
        >
        <label
          >指定资源授权，每行一项<textarea
            rows="5"
            v-model="extra"
            placeholder="agent.execute:Agent标识&#10;tool.execute:工具标识&#10;knowledge.read:知识库ID"
          />
        </label>
        <p class="hint">
          全局授权覆盖同类资源限制。需要限定资源时，请取消相应的全局权限。
        </p>
      </template>
      <BaseButton type="submit" variant="primary" :busy="busy">保存</BaseButton>
    </form>
  </BaseDrawer>
</template>
<style scoped>
.iam-row {
  display: grid;
  grid-template-columns: minmax(130px, 1fr) 3fr auto;
  gap: 18px;
  align-items: center;
  padding: 14px 0;
  border-bottom: 1px solid var(--line);
  overflow-wrap: anywhere;
}
.iam-row small {
  display: block;
  color: var(--muted);
  font-weight: 400;
  margin-top: 4px;
}
.scroll {
  overflow: auto;
}
.scroll td {
  max-width: 320px;
  overflow-wrap: anywhere;
}
@media (max-width: 640px) {
  .iam-row {
    grid-template-columns: 1fr auto;
  }
  .iam-row div {
    grid-column: 1/-1;
    grid-row: 2;
  }
}
</style>
