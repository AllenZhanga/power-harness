<script setup lang="ts">
import { confirmAction } from "./dialogs";
import TrialSummary from "./components/TrialSummary.vue";
import { useSubmission } from "./submission";
import { useResourcePage } from "./resourcePage";
import { watch, ref, onMounted, onUnmounted, computed } from "vue";
import { can, api, act, notice, pretty, statusLabel, time } from "./api";
const { busy, submit } = useSubmission();
const agents = ref<any[]>([]);
const fixtureDoc = computed(() => {
  try {
    const value = JSON.parse(fixture.value);
    return value && !Array.isArray(value) && typeof value === "object"
      ? value
      : null;
  } catch {
    return null;
  }
});
const expectedDoc = computed(() => {
  try {
    const value = JSON.parse(expected.value);
    return value && !Array.isArray(value) && typeof value === "object"
      ? value
      : null;
  } catch {
    return null;
  }
});
function setFixture(key: string, value: any) {
  fixture.value = pretty({ ...JSON.parse(fixture.value), [key]: value });
}
function step(index: number, key: string, value: unknown) {
  const steps = [...fixtureDoc.value.steps];
  steps[index] = { ...steps[index], [key]: value };
  setFixture("steps", steps);
}
const invalidRules = ref(new Set<number>());
function editRule(index: number, event: Event) {
  const field = event.target as HTMLTextAreaElement;
  try {
    const rule = JSON.parse(field.value || "{}");
    if (!rule || typeof rule !== "object" || Array.isArray(rule)) throw Error();
    if (index < 0) {
      const enabled = Object.keys(rule).length > 0;
      setFixture("simulation", enabled ? rule : undefined);
      mode.value = enabled ? "simulation" : "mock";
    } else step(index, "expected", rule);
    field.setCustomValidity("");
    invalidRules.value.delete(index);
  } catch {
    field.setCustomValidity("请输入 JSON 对象");
    field.reportValidity();
    invalidRules.value.add(index);
  }
}
function setExpected(key: string, value: string) {
  const doc = JSON.parse(expected.value);
  if (value) doc[key] = value;
  else delete doc[key];
  expected.value = pretty(doc);
}
const cases = ref<any[]>([]),
  executions = ref<any[]>([]),
  selected = ref<any>(null),
  name = ref(""),
  fixture = ref("{}"),
  expected = ref("{}"),
  mode = ref("mock"),
  report = ref<any>(null),
  timer = ref<any>(),
  creating = ref(false);
const comparison = ref("");
const section = ref("cases");
const signature = computed(() =>
  JSON.stringify([name.value, fixture.value, expected.value]),
);
const saved = ref("");
const { id, isNew, inDetail, open, createPage, created, back } =
  useResourcePage(
    () => inDetail.value && !!saved.value && saved.value !== signature.value,
  );
const reportOpen = computed({
  get: () => !!report.value,
  set: () => {
    report.value = null;
  },
});
const more = ref(false);
async function loadReports(append = false) {
  const list = append ? executions.value : [];
  const { items } = await api("/test-executions?cursor=" + list.length);
  executions.value = [...list, ...items];
  more.value = items.length === 50;
}
async function removeTest(execution: boolean) {
  const item = execution ? report.value : selected.value;
  const label = execution ? "删除执行记录" : "删除用例";
  const target = execution
    ? "执行记录 " + item.id + " 及其专属测试会话。回放源会话会保留"
    : "测试用例“" + item.name + "”";
  if (
    !(await confirmAction(
      label + "？",
      "将永久删除" + target + "。此操作无法恢复。",
      label,
    ))
  )
    return;
  let deleted = false;
  await submit(async () => {
    if (execution) {
      await api("/test-executions/" + item.id, "DELETE");
      report.value = null;
    } else {
      await api(
        `/test-cases/${item.id}?expected_version=${item.revision}`,
        "DELETE",
      );
      saved.value = "";
      selected.value = null;
      deleted = true;
    }
    await load();
    notice.value = label + "成功";
  });
  if (deleted) back();
}
async function load() {
  cases.value = (await api("/test-cases")).items;
  await loadReports();
  if (!can("config.read")) return;
  agents.value = (await api("/configs")).items.filter(
    (x: any) =>
      x.kind === "agent" && x.status === "active" && x.published_version_id,
  );
}
function choose(c: any) {
  comparison.value = "";
  mode.value = c.fixture.simulation ? "simulation" : "mock";
  selected.value = c;
  name.value = c.name;
  fixture.value = pretty(c.fixture);
  expected.value = pretty(c.expected);
  creating.value = false;
  report.value = null;
}
function create() {
  selected.value = null;
  creating.value = true;
  name.value = "";
  fixture.value = pretty({
    agent: "",
    steps: [{ content: "" }],
  });
  mode.value = "mock";
  comparison.value = "";
  expected.value = pretty({ status: "completed" });
  report.value = null;
}
async function save() {
  await submit(async () => {
    const body = {
      name: name.value,
      fixture: JSON.parse(fixture.value),
      expected: JSON.parse(expected.value),
    };
    const c = await api(
      selected.value ? `/test-cases/${selected.value.id}` : "/test-cases",
      selected.value ? "PATCH" : "POST",
      body,
    );
    await load();
    const wasNew = creating.value;
    choose(c);
    saved.value = signature.value;
    if (wasNew) await created(c.id);
    notice.value = "测试用例已保存";
  });
}
async function execute() {
  await submit(async () => {
    const r = await api("/test-executions", "POST", {
      test_case_ref: selected.value.id,
      mode: mode.value,
      compare_agent:
        (mode.value === "simulation" && comparison.value.trim()) || undefined,
    });
    report.value = r;
    notice.value = "测试已提交";
    await load();
  });
}
async function show(r: any) {
  report.value = await api("/test-executions/" + r.id);
}
async function updateReport(id: string) {
  const out = await api("/test-executions/" + id);
  if (report.value?.id === id) {
    report.value = out;
    await load();
  }
}
function syncPage() {
  invalidRules.value.clear();
  selected.value = null;
  creating.value = false;
  saved.value = "";
  report.value = null;
  if (isNew.value) create();
  else if (id.value) {
    const entry = cases.value.find((c) => c.id === id.value);
    if (!entry) throw Error("找不到该测试用例");
    choose(entry);
  }
  saved.value = signature.value;
}
watch([id, isNew], () => act(async () => syncPage()));
onMounted(() => {
  act(async () => {
    await load();
    syncPage();
  });
  timer.value = setInterval(() => {
    if (report.value && ["queued", "running"].includes(report.value.status))
      updateReport(report.value.id).catch(() => {});
  }, 1800);
});
onUnmounted(() => clearInterval(timer.value));
</script>
<template>
  <PageHeader
    v-if="!inDetail"
    eyebrow="BEHAVIOR EVALUATIONS"
    title="测试用例"
    description="保存多轮输入和判断标准。可使用模拟模型、模拟工具或限制写入的方式验证流程。"
    ><template #actions
      ><BaseButton class="primary" @click="createPage"
        ><AppIcon name="plus" />新建用例</BaseButton
      ></template
    ></PageHeader
  >
  <div v-show="!inDetail">
    <div class="tabs">
      <BaseButton
        :class="{ active: section === 'cases' }"
        @click="section = 'cases'"
        >测试用例 · {{ cases.length }}</BaseButton
      ><BaseButton
        :class="{ active: section === 'history' }"
        @click="section = 'history'"
        >最近执行 · {{ executions.length }}</BaseButton
      >
    </div>
    <section v-if="section === 'cases'" class="panel resource-list">
      <ResourceRow
        v-for="c in cases"
        :key="c.id"
        icon="tests"
        :title="c.name"
        :subtitle="'版本 ' + c.revision"
        :summary="c.fixture.agent"
        @click="open(c.id)"
      />
      <EmptyState
        v-if="!cases.length"
        title="暂无测试用例"
        description="创建用例，保存多轮输入和判断标准。"
        icon="tests"
      />
    </section>
    <section v-else class="panel resource-list">
      <ResourceRow
        v-for="r in executions"
        :key="r.id"
        icon="activity"
        :title="cases.find((c) => c.id === r.test_case_id)?.name || r.mode"
        :subtitle="r.mode"
        :summary="time(r.created_at)"
        @click="act(() => show(r))"
        ><StatusBadge :status="r.status"
      /></ResourceRow>
      <BaseButton
        v-if="more"
        :disabled="busy"
        @click="submit(() => loadReports(true))"
        >加载更多记录</BaseButton
      >
      <EmptyState
        v-if="!executions.length"
        title="还没有执行记录"
        icon="runs"
      />
    </section>
  </div>
  <template v-if="inDetail">
    <BackToList label="测试用例" @click="back" />
    <section class="panel resource-detail" v-if="selected || creating">
      <h2 style="margin-bottom: 18px">
        {{ creating ? "新建测试用例" : selected.name }}
      </h2>
      <template v-if="selected || creating"
        ><form class="form-stack" @submit.prevent="save">
          <label>用例名称<input v-model="name" required /></label>
          <template v-if="fixtureDoc && expectedDoc"
            ><label
              >测试 Agent<BaseSelect
                aria-label="测试 Agent"
                required
                :value="fixtureDoc.agent"
                @change="
                  setFixture(
                    'agent',
                    ($event.target as HTMLSelectElement).value,
                  )
                "
              >
                <option disabled value="">
                  {{ agents.length ? "请选择 Agent" : "暂无已发布的 Agent" }}
                </option>
                <option
                  v-if="
                    fixtureDoc.agent &&
                    !agents.some((a) => a.config_key === fixtureDoc.agent)
                  "
                  :value="fixtureDoc.agent"
                >
                  {{ fixtureDoc.agent }}
                </option>
                <option v-for="a in agents" :value="a.config_key">
                  {{ a.name }}
                </option>
              </BaseSelect></label
            >
            <div class="section-title">
              <h3>多轮对话</h3>
              <BaseButton
                type="button"
                class="small"
                @click="
                  setFixture('steps', [
                    ...(fixtureDoc.steps || []),
                    { content: '' },
                  ])
                "
                ><AppIcon name="plus" :size="15" />添加一轮</BaseButton
              >
            </div>
            <section
              v-for="(s, i) in fixtureDoc.steps || []"
              :key="i"
              class="test-step"
            >
              <div class="section-title">
                <h4>第 {{ Number(i) + 1 }} 轮</h4>
                <BaseButton
                  type="button"
                  class="icon-button"
                  :aria-label="'删除第 ' + (Number(i) + 1) + ' 轮'"
                  @click="
                    setFixture(
                      'steps',
                      fixtureDoc.steps.filter((_: any, n: number) => n !== i),
                    )
                  "
                  ><AppIcon name="close" :size="16"
                /></BaseButton>
              </div>
              <div class="form-grid">
                <label
                  >参与者 ID<input
                    :value="s.sender_id || ''"
                    @input="
                      step(
                        Number(i),
                        'sender_id',
                        ($event.target as HTMLInputElement).value,
                      )
                    " /></label
                ><label
                  >参与者名称<input
                    :value="s.sender_name || ''"
                    @input="
                      step(
                        Number(i),
                        'sender_name',
                        ($event.target as HTMLInputElement).value,
                      )
                    "
                /></label>
              </div>
              <label v-if="typeof s.content === 'string'"
                >发言<textarea
                  :value="s.content"
                  rows="3"
                  @input="
                    step(
                      Number(i),
                      'content',
                      ($event.target as HTMLTextAreaElement).value,
                    )
                  "
                />
              </label>
              <p v-else class="hint">
                此轮使用结构化媒体内容，请展开完整 JSON 编辑。
              </p>
              <label
                >本轮目标<input
                  :value="s.goal || ''"
                  @input="
                    step(
                      Number(i),
                      'goal',
                      ($event.target as HTMLInputElement).value,
                    )
                  "
              /></label>
              <details>
                <summary>本轮断言</summary>
                <p class="hint">
                  actions
                  按顺序匹配工具和参数，空数组表示禁止执行外部动作。forbid_tools
                  可拦截模型尝试调用的工具名。也可核对
                  task、facts、absent、claim、evidence、applied、outcome 和
                  forbid。
                </p>
                <label
                  >预期 JSON<textarea
                    :value="pretty(s.expected || {})"
                    rows="4"
                    @change="editRule(Number(i), $event)"
                  />
                </label>
              </details>
            </section>
            <details>
              <summary>模拟规则</summary>
              <p class="hint">
                用工具名分组。按顺序匹配 when，每条规则可声明
                kind、output、applied 和 receipt。缺失规则时测试失败。
              </p>
              <label
                >规则 JSON<textarea
                  :value="pretty(fixtureDoc.simulation || {})"
                  rows="6"
                  @change="editRule(-1, $event)"
                />
              </label>
            </details>
            <h3>工程断言</h3>
            <div class="form-grid">
              <label
                >预期最终状态<input
                  :value="expectedDoc.status || ''"
                  placeholder="如 completed，留空不检查"
                  @input="
                    setExpected(
                      'status',
                      ($event.target as HTMLInputElement).value,
                    )
                  " /></label
              ><label
                >回复包含<input
                  :value="expectedDoc.reply_contains || ''"
                  placeholder="留空不检查"
                  @input="
                    setExpected(
                      'reply_contains',
                      ($event.target as HTMLInputElement).value,
                    )
                  "
              /></label></div
          ></template>
          <details :open="!fixtureDoc || !expectedDoc">
            <summary>完整输入与断言 JSON</summary>
            <label
              >输入步骤 fixture<JsonEditor v-model="fixture" rows="10" /></label
            ><label
              >预期 expected<JsonEditor v-model="expected" rows="6"
            /></label>
          </details>
          <p class="hint">
            expected 可使用 state_checks，通过 JSON Pointer 和 equals
            核对实际记忆；自然对话还需结合逐轮原文审阅。
          </p>
          <div class="toolbar">
            <label v-if="selected && mode === 'simulation'"
              >对比 Agent（可选）<input
                placeholder="agent-key@版本"
                v-model="comparison"
            /></label>
            <BaseButton class="primary" :disabled="busy || !!invalidRules.size"
              >保存用例</BaseButton
            ><BaseSelect v-if="selected" v-model="mode" aria-label="测试模式">
              <option value="mock">Mock · 固定响应</option>
              <option value="simulation">模型决策 · 模拟工具</option>
              <option value="sandbox">
                按配置调用模型 · 限制写入
              </option></BaseSelect
            ><BaseButton
              v-if="selected"
              type="button"
              :disabled="busy || !!invalidRules.size || signature !== saved"
              @click="execute"
              >执行测试 →</BaseButton
            >
            <BaseButton
              v-if="selected"
              type="button"
              class="danger"
              :disabled="busy || signature !== saved"
              @click="removeTest(false)"
              >删除用例</BaseButton
            >
          </div>
        </form>
        <p class="hint" style="margin-top: 15px">
          模拟工具模式可用真实模型，知识库按实际授权只读查询。限制写入模式可以调用真实只读工具。记录回放
          从运行记录发起，固定原始输入和模型结果，不用于评估新提示词。
        </p></template
      >
    </section></template
  >
  <BaseDrawer v-model="reportOpen" title="执行报告" :busy="busy" wide>
    <div v-if="report">
      <StatusBadge :status="report.status">{{
        statusLabel(report.status)
      }}</StatusBadge>
      <p class="hint">
        此报告反映配置断言是否通过。回答是否自然、完整，需要逐轮审阅；工程通过不代表回答质量通过。
      </p>
      <BaseButton
        v-if="!['queued', 'running'].includes(report.status)"
        type="button"
        class="small danger"
        :disabled="busy"
        @click="removeTest(true)"
        >删除执行记录</BaseButton
      >
      <TrialSummary v-if="report.assertions" :report="report.assertions" />
      <details :open="!!report.assertions?.error">
        <summary>原始报告</summary>
        <pre class="detail-pre">{{ pretty(report) }}</pre>
      </details>
    </div></BaseDrawer
  >
</template>
