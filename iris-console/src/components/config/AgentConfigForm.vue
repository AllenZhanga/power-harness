<script setup lang="ts">
import { gaps } from "./model-checks";
import JsonObjectField from "./JsonObjectField.vue";
import { computed, ref, onMounted, watch } from "vue";
import { api } from "../../api";
import { referenceKey, selectReference } from "../../agent-capabilities";
const knowledge = ref<any[]>([]);
onMounted(async () => {
  knowledge.value = (await api("/knowledge")).items;
});
import { useDocument } from "./useDocument";
const props = defineProps<{
    modelValue: string;
    readonly: boolean;
    references: any[];
  }>(),
  emit = defineEmits<{ (e: "update:modelValue", v: string): void }>();
const { doc, update, toggle } = useDocument(props, emit);
function toggleBuiltin(key: string, checked: boolean) {
  const next = { ...doc.value };
  next.builtin_tools = selectReference(next.builtin_tools || [], key, checked);
  if (key === "write_memory" && !checked) delete next.advanced_memory;
  emit("update:modelValue", JSON.stringify(next, null, 2));
}
function bind(
  field: "knowledge_bases" | "skills",
  value: string,
  checked: boolean,
) {
  const next = {
    ...doc.value,
    [field]: selectReference(doc.value[field] || [], value, checked),
  };
  const option =
    field === "skills" ? "resident_skills" : "prefetch_knowledge_bases";
  if (!checked && next[option]) {
    next[option] = selectReference(next[option], value, false);
    if (!next[option].length) delete next[option];
  }
  emit("update:modelValue", JSON.stringify(next, null, 2));
}
const section = ref("basic");
const capabilityQuery = ref("");
const toolLabel = (ref: unknown) => {
  if (typeof ref !== "string") return "未指定工具";
  return (
    props.references.find(
      (r) => r.kind === "tool" && r.config_key === referenceKey(ref),
    )?.name || ref
  );
};
const enabledToolKeys = computed(() => {
  const enabled = new Set<string>((doc.value.tools || []).map(referenceKey));
  if (doc.value.knowledge_bases?.length) {
    enabled.add("search_knowledge");
    enabled.add("read_knowledge");
  }
  return enabled;
});
const missingSkillTools = computed(() => {
  return (doc.value.skills || []).flatMap((ref: string) => {
    // The catalog describes the current release, not a pinned historical manifest.
    if (ref.includes("@")) return [];
    const skill = props.references.find(
      (r) => r.kind === "skill" && r.config_key === referenceKey(ref),
    );
    const required = skill?.published_document?.required_tools || [];
    const missing = required.filter(
      (key: string) => !enabledToolKeys.value.has(referenceKey(key)),
    );
    return missing.length
      ? [{ name: skill?.name || ref, tools: missing.map(toolLabel).join("、") }]
      : [];
  });
});
const available = (kind: string) =>
  props.references.filter(
    (r) =>
      r.kind === kind &&
      r.status === "active" &&
      r.published_version_id &&
      (!["tool", "skill"].includes(kind) ||
        !capabilityQuery.value ||
        (r.name + " " + r.published_document?.description)
          .toLowerCase()
          .includes(capabilityQuery.value.toLowerCase())),
  );
const base = (value: string) => (value || "").split("@")[0];
const chosen = (field: string, key: string) =>
  (doc.value[field] || []).some((v: string) => base(v) === key);
const automaticRespond = computed(
  () =>
    doc.value.output_format === "json" || doc.value.require_respond === true,
);
const builtinTools = [
  [
    "update_task",
    "管理会话任务",
    "按发言人跟踪目标与进度，支持暂停和恢复。由模型决定何时记录",
  ],
  [
    "write_memory",
    "保存记忆",
    "由模型选择要记住或更正的事实。只需归属、名称和内容",
  ],
  [
    "read_memory",
    "按需读取记忆",
    "按参与者和键前缀回读有效事实。启用后自动限制提示中的事实数量",
  ],
  ["read_session_history", "读取历史消息", "按来源编号读取原始消息"],
  ["read_run_result", "读取历史业务结果", "按字段读取此前返回的 JSON"],
  ["read_tool_result", "读取历史工具证据", "读取工具原始结果，不重新执行业务"],
  ["respond", "返回业务结果与交接", "按需返回文字、数据或交接状态"],
];
const variables = [
  ["participants", "参与者身份"],
  ["current_messages", "本轮消息来源"],
  ["memory", "已保存的记忆"],
  ["context", "调用方补充内容"],
  ["tool_evidence", "历史工具证据索引"],
  ["prior_results", "历史业务结果索引"],
  ["budget", "当前预算与剩余额度"],
  ["model_parameters", "实际模型参数"],
  ["variables", "固定变量"],
];
function insert(name: string) {
  update(
    "instructions",
    (doc.value.instructions || "") + "\n{{" + name + "}}\n",
  );
}
const problem = defineModel<string>("problem", { required: true });
const invalidVariables = ref(false);
const invalidSchema = ref(false);
watch(
  [invalidVariables, invalidSchema],
  () => {
    problem.value = invalidVariables.value
      ? "基础中的固定变量 JSON"
      : invalidSchema.value
        ? "输出与安全中的 JSON Schema"
        : "";
  },
  { flush: "sync" },
);
function output(format: string) {
  const next: Record<string, any> = { ...doc.value, output_format: format };
  if (format === "text") {
    invalidSchema.value = false;
    delete next.output_schema;
  }
  emit("update:modelValue", JSON.stringify(next, null, 2));
}

const budgets = [
  ["max_model_calls", "模型调用上限"],
  ["max_tool_calls", "工具调用上限"],
  ["max_same_action_retries", "相同工具重试上限"],
  ["max_active_duration_ms", "活动时间上限（毫秒）"],
  ["max_input_chars", "输入字符上限"],
  ["max_output_tokens_per_call", "每轮输出 Token 上限"],
];
const warnings = ref<any[]>([]);
let pending = 0;
watch(
  () => props.modelValue,
  (value, _, cleanup) => {
    const id = ++pending;
    warnings.value = [];
    const timer = setTimeout(async () => {
      try {
        const result = await api("/config-previews/agent", "POST", {
          document: JSON.parse(value),
          input: "预览",
          context: {},
        });
        if (pending === id) warnings.value = result.warnings || [];
      } catch {
        /* Incomplete drafts are validated on save. */
      }
    }, 500);
    cleanup(() => clearTimeout(timer));
  },
  { immediate: true },
);
const defaultGuard = computed(
  () =>
    props.references.find(
      (r) => r.kind === "workspace" && r.config_key === "default",
    )?.published_document?.guardrail_instructions || "",
);
function setGuard(enabled: boolean) {
  update("guardrail", {
    ...(doc.value.guardrail || {}),
    enabled,
    instructions:
      doc.value.guardrail?.instructions || (enabled ? defaultGuard.value : ""),
  });
}
const defaultModel = computed(
  () =>
    props.references.find(
      (r) => r.kind === "workspace" && r.config_key === "default",
    )?.published_document?.default_model,
);
const currentModel = computed(() => {
  const key = doc.value.model || defaultModel.value || "";
  const name =
    chatModels.value.find((m) => m.config_key === referenceKey(key))?.name ||
    key;
  return doc.value.model ? name : name ? name + "（默认）" : "尚未选择对话模型";
});
const chatModels = computed(() =>
  available("model").filter((m) => m.model_type === "chat"),
);
</script>
<template>
  <div class="agent-sections">
    <div class="section-tabs" role="tablist" aria-label="Agent 设置">
      <BaseButton
        v-for="[key, title, icon] in [
          ['basic', '基础', 'agent'],
          ['capabilities', '能力', 'resources'],
          ['output', '输出与安全', 'shield'],
          ['advanced', '高级', 'adjustments'],
        ]"
        :key="key"
        role="tab"
        :aria-selected="section === key"
        :class="{ active: section === key }"
        @click="section = key"
        ><AppIcon :name="icon" :size="17" />{{ title }}</BaseButton
      >
    </div>
    <BaseButton
      v-if="section !== 'advanced'"
      class="model-shortcut small"
      @click="section = 'advanced'"
      :title="currentModel"
      ><AppIcon name="model" :size="15" />对话模型 ·
      <span>{{ currentModel }}</span><AppIcon name="next" :size="14"
    /></BaseButton>
  </div>
  <fieldset :disabled="readonly" class="config-form agent-business-form">
    <section class="agent-section" v-show="section === 'basic'">
      <div class="agent-section-heading">
        <AppIcon name="agent" />
        <div>
          <h3>人设</h3>
          <p>它是谁，以及如何与人交流。都可以留空。</p>
        </div>
      </div>
      <label
        >角色与身份<textarea
          aria-label="角色与身份"
          :value="doc.persona || ''"
          rows="3"
          placeholder="例如：你是售后服务助手，帮助当前发言人解决眼前的问题。"
          @input="
            update('persona', ($event.target as HTMLTextAreaElement).value)
          "
        />
      </label>
      <label
        >发言风格<textarea
          aria-label="发言风格"
          :value="doc.reply_instructions || ''"
          rows="3"
          placeholder="例如：自然、简洁；先回应当前问题，每次只问最必要的一项。"
          @input="
            update(
              'reply_instructions',
              ($event.target as HTMLTextAreaElement).value,
            )
          "
        />
      </label>
    </section>
    <section class="agent-section" v-show="section === 'basic'">
      <div class="agent-section-heading">
        <AppIcon name="file" />
        <div>
          <h3>提示词</h3>
          <p>说明目标和边界，处理过程由模型自主决定。</p>
        </div>
      </div>
      <label
        >提示词<textarea
          aria-label="提示词"
          :value="doc.instructions || ''"
          rows="9"
          placeholder="可以直接写要求，也可以从下方插入运行变量。"
          @input="
            update('instructions', ($event.target as HTMLTextAreaElement).value)
          "
        />
      </label>
      <details class="variable-picker">
        <summary>插入运行变量</summary>
        <p class="hint">
          变量按引用注入实际数据，配置预览与运行时都能查看。没有引用就不额外注入；对话历史始终保存。变量作为数据消息发送，不升级为系统指令。
        </p>
        <div class="chip-row">
          <button
            v-for="[key, title] in variables"
            :key="key"
            type="button"
            class="small text-action"
            @click="insert(key)"
          >
            {{ title }} <code v-text="'{{' + key + '}}'" />
          </button>
        </div>
        <p class="hint">
          看见记忆不等于可以修改记忆。需要保存或回读时，在工具列表中选择对应工具。
        </p>
        <JsonObjectField
          label="固定变量 JSON"
          :value="doc.variables"
          :rows="3"
          v-model:invalid="invalidVariables"
          @change="update('variables', $event)"
        />
      </details>
      <details class="variable-picker">
        <summary>移动工作台推荐问题</summary>
        <label
          >每行一个问题，最多展示前三个。点选后可编辑，需手动发送。
          <textarea
            aria-label="移动工作台推荐问题"
            rows="3"
            :value="doc.conversation_starters || ''"
            @input="
              update(
                'conversation_starters',
                ($event.target as HTMLTextAreaElement).value,
              )
            "
          />
        </label>
      </details>
    </section>
    <section class="agent-section" v-show="section === 'capabilities'">
      <div class="agent-section-heading">
        <AppIcon name="resources" />
        <div>
          <h3>工具与 Skill</h3>
          <p>添加所需能力，模型按需选择。Skill 不会自行获得未授权工具。</p>
        </div>
      </div>
      <input
        v-model="capabilityQuery"
        aria-label="搜索工具与 Skill"
        placeholder="搜索工具与 Skill…"
        class="capability-search"
      />
      <h4>业务工具</h4>
      <div class="capability-cards">
        <label
          v-for="t in available('tool')"
          :key="t.id"
          class="capability-card"
          :class="{ chosen: chosen('tools', t.config_key) }"
          ><input
            type="checkbox"
            :aria-label="t.name"
            :checked="chosen('tools', t.config_key)"
            @change="
              toggle(
                'tools',
                t.config_key,
                ($event.target as HTMLInputElement).checked,
              )
            "
          /><span
            ><strong>{{ t.name }}</strong
            ><small>{{ t.published_document?.description }}</small></span
          ></label
        >
      </div>
      <p v-if="!available('tool').length" class="hint">
        暂无已发布的业务工具，可以留空。
      </p>
      <p class="hint">工具可以全部留空，直接与模型对话。</p>
      <div
        v-if="missingSkillTools.length"
        class="validation invalid"
        role="alert"
      >
        <p v-for="item in missingSkillTools" :key="item.name">
          “{{ item.name }}”声明需要工具：{{
            item.tools
          }}。请添加这些工具，或取消该 Skill；草稿仍可保存。
        </p>
      </div>
      <details>
        <summary>添加平台工具</summary>
        <p class="hint">
          任务和记忆可分别开启。即使两项都关闭，模型也能直接调用已授权的业务工具，连续完成多步操作。
        </p>
        <div class="capability-cards">
          <label
            v-for="[key, title, description] in builtinTools"
            :key="key"
            class="capability-card"
            :class="{ chosen: chosen('builtin_tools', key) }"
            ><input
              type="checkbox"
              :aria-label="title"
              :checked="
                chosen('builtin_tools', key) ||
                (key === 'respond' && automaticRespond)
              "
              :disabled="readonly || (key === 'respond' && automaticRespond)"
              @change="
                toggleBuiltin(key, ($event.target as HTMLInputElement).checked)
              "
            /><span
              ><strong>{{ title }}</strong
              ><small>{{ description }}</small></span
            ></label
          >
        </div>
        <label
          v-if="chosen('builtin_tools', 'write_memory')"
          class="capability-card"
          :class="{ chosen: doc.advanced_memory }"
        >
          <input
            type="checkbox"
            aria-label="高级记忆参数"
            :checked="doc.advanced_memory === true"
            :disabled="readonly"
            @change="
              update(
                'advanced_memory',
                ($event.target as HTMLInputElement).checked,
              )
            "
          />
          <span
            ><strong>高级记忆参数</strong>
            <small
              >需要逐字引用消息、核对工具结果、设置有效期、管理依赖或撤回事实时再开启。普通对话无需开启。</small
            ></span
          >
        </label>
      </details>
      <h4>知识库</h4>
      <p class="hint">
        默认由模型决定何时检索和回读。开启预检索后，本轮最后一条发言的文本会先用于查询所选库，模型仍可补查或忽略结果。
      </p>
      <div class="capability-cards">
        <div
          v-for="item in knowledge"
          :key="item.id"
          class="capability-card binding-card"
          :class="{ chosen: chosen('knowledge_bases', item.id) }"
        >
          <label>
            <input
              type="checkbox"
              :aria-label="'知识库：' + item.name"
              :checked="chosen('knowledge_bases', item.id)"
              @change="
                bind(
                  'knowledge_bases',
                  item.id,
                  ($event.target as HTMLInputElement).checked,
                )
              "
            />
            <span
              ><strong>{{ item.name }}</strong
              ><small>{{ item.description }}</small></span
            >
          </label>
          <label
            v-if="chosen('knowledge_bases', item.id)"
            class="binding-option"
          >
            <input
              type="checkbox"
              :aria-label="'每轮预检索：' + item.name"
              :checked="chosen('prefetch_knowledge_bases', item.id)"
              @change="
                toggle(
                  'prefetch_knowledge_bases',
                  item.id,
                  ($event.target as HTMLInputElement).checked,
                )
              "
            />
            每轮预检索
          </label>
        </div>
      </div>
      <p v-if="!knowledge.length" class="hint">
        暂无知识库。可前往<RouterLink to="/knowledge">知识库</RouterLink
        >导入资料。
      </p>
      <h4>Skill</h4>
      <p class="hint">
        默认按需加载。常驻时每轮都提供方法和资源目录，附件仍按需读取，会增加输入用量。
      </p>
      <div class="capability-cards">
        <div
          v-for="item in available('skill')"
          :key="item.id"
          class="capability-card binding-card"
          :class="{ chosen: chosen('skills', item.config_key) }"
        >
          <label>
            <input
              type="checkbox"
              :aria-label="item.name"
              :checked="chosen('skills', item.config_key)"
              @change="
                bind(
                  'skills',
                  item.config_key,
                  ($event.target as HTMLInputElement).checked,
                )
              "
            />
            <span
              ><strong>{{ item.name }}</strong
              ><small>{{ item.published_document?.description }}</small></span
            >
          </label>
          <label
            v-if="chosen('skills', item.config_key)"
            class="binding-option"
          >
            <input
              type="checkbox"
              :aria-label="'常驻加载：' + item.name"
              :checked="chosen('resident_skills', item.config_key)"
              @change="
                toggle(
                  'resident_skills',
                  item.config_key,
                  ($event.target as HTMLInputElement).checked,
                )
              "
            />
            常驻加载
          </label>
        </div>
      </div>
      <p v-if="!available('skill').length" class="hint">
        无需方法或资料包时留空。
      </p>
      <p
        v-if="(doc.skills || []).some((ref: string) => ref.includes('@'))"
        class="hint"
      >
        固定版本 Skill 的工具依赖会在发布前按对应版本核对。
      </p>
    </section>
    <section class="agent-section" v-show="section === 'output'">
      <div class="agent-section-heading">
        <AppIcon name="json" />
        <div>
          <h3>返回格式</h3>
          <p>API 外层始终是 JSON；这里选择模型交付内容的格式。</p>
        </div>
      </div>
      <div class="output-options">
        <label
          ><input
            type="radio"
            name="output_format"
            aria-label="文本返回"
            :checked="(doc.output_format || 'text') === 'text'"
            @change="output('text')"
          />文本</label
        ><label
          ><input
            type="radio"
            name="output_format"
            aria-label="JSON返回"
            :checked="doc.output_format === 'json'"
            :disabled="!!doc.require_respond"
            @change="output('json')"
          />JSON</label
        >
      </div>
      <p class="hint">
        文本放在 reply，未开启交付校验时可实时显示。JSON 放在 result，可附带文字
        reply；不把 JSON 编码进 reply 字符串。业务数据完整校验后一次返回。
      </p>
      <label class="capability-card">
        <input
          type="checkbox"
          :checked="doc.require_respond === true"
          :disabled="
            readonly || (!doc.require_respond && doc.output_format === 'json')
          "
          @change="
            update(
              'require_respond',
              ($event.target as HTMLInputElement).checked,
            )
          "
        />
        <span
          ><strong>要求明确结束状态</strong>
          <small
            >仅用于文本回复。自动启用
            respond，校验后再显示答复。格式错误最多纠正一次，仍无效则返回错误，不生成代答。</small
          >
        </span>
      </label>
      <details v-if="doc.output_format === 'json'">
        <summary>约束 JSON 字段（可选）</summary>
        <JsonObjectField
          label="JSON Schema"
          :value="doc.output_schema"
          :rows="6"
          v-model:invalid="invalidSchema"
          @change="update('output_schema', $event)"
        />
      </details>
    </section>
    <section class="agent-section" v-show="section === 'output'">
      <div class="agent-section-heading">
        <AppIcon name="shield" />
        <div>
          <h3>安全护栏</h3>
          <p>仅在开启后，审查最终回复再决定是否交付。</p>
        </div>
      </div>
      <label class="inline-check"
        ><input
          type="checkbox"
          aria-label="启用回复安全护栏"
          :checked="!!doc.guardrail?.enabled"
          @change="setGuard(($event.target as HTMLInputElement).checked)"
        />启用回复安全护栏</label
      >
      <div v-if="doc.guardrail?.enabled" class="form-stack">
        <label class="check-label"
          ><input
            type="checkbox"
            :checked="!!doc.guardrail?.require_evidence"
            :disabled="readonly"
            @change="
              update(
                'guardrail.require_evidence',
                ($event.target as HTMLInputElement).checked,
              )
            "
          />核验事实来源和操作回执</label
        >
        <p v-if="doc.guardrail?.require_evidence" class="hint">
          审核模型会收到工具结果、明确拒绝的业务状态、可见知识片段、已读取的
          Skill
          资料及相关上下文。请在下方说明如何核对依据。外部事实需引用有效来源，本轮操作需引用成功写入记录。
        </p>
        <label class="check-label"
          ><input
            type="checkbox"
            :disabled="readonly"
            :checked="!!doc.guardrail?.allow_correction"
            @change="
              update(
                'guardrail.allow_correction',
                ($event.target as HTMLInputElement).checked,
              )
            "
          />拦截后允许模型纠正一次</label
        >
        <p class="hint">
          默认直接拦截。开启后，预算允许时可只读补查或改写，再次通过审核才交付。已开启明确结束状态时，只能重新提交
          respond。
        </p>
        <label
          >护栏审查提示词<textarea
            aria-label="护栏审查提示词"
            :value="doc.guardrail?.instructions || ''"
            rows="5"
            placeholder="说明允许和拦截的内容。审查对象是文字和 JSON，使用 review_reply 返回 allow 或 block。"
            @input="
              update(
                'guardrail.instructions',
                ($event.target as HTMLTextAreaElement).value,
              )
            "
          />
        </label>
        <label
          >护栏模型<BaseSelect
            aria-label="护栏模型"
            :value="doc.guardrail?.model || ''"
            @change="
              update(
                'guardrail.model',
                ($event.target as HTMLSelectElement).value || undefined,
              )
            "
          >
            <option value="">使用当前 Agent 模型</option>
            <option v-for="m in chatModels" :key="m.id" :value="m.config_key">
              {{ m.name }}
            </option>
          </BaseSelect></label
        >
        <p class="hint">
          开启后增加一次审查调用，计入原预算；拦截或审查失败时不交付原文，不自动改写。SSE
          会等待审查通过再显示最终文字，不提前泄露草稿。未审媒体回复会停止交付。
        </p>
      </div>
    </section>
  </fieldset>
  <details v-show="section === 'advanced'" class="agent-advanced" open>
    <summary>
      <span
        ><strong>模型与资源限制</strong><small>通常继承平台默认值</small></span
      ><span>高级设置</span>
    </summary>
    <fieldset :disabled="readonly" class="config-form form-stack advanced-body">
      <label
        >对话模型<BaseSelect
          aria-label="对话模型"
          :value="doc.model || ''"
          @change="
            update(
              'model',
              ($event.target as HTMLSelectElement).value || undefined,
            )
          "
        >
          <option value="">
            {{ defaultModel ? "继承平台默认模型" : "请选择对话模型" }}
          </option>
          <option v-for="m in chatModels" :key="m.id" :value="m.config_key">
            {{ m.name }}
          </option>
        </BaseSelect></label
      >
      <p class="hint" v-if="warnings.length">
        依赖能力 · {{ gaps(warnings) }}。可在模型版本页逐项检测。
      </p>
      <label
        >语音转写模型<BaseSelect
          aria-label="语音转写模型"
          :value="doc.asr_model || ''"
          @change="
            update(
              'asr_model',
              ($event.target as HTMLSelectElement).value || undefined,
            )
          "
        >
          <option value="">不使用语音输入</option>
          <option
            v-for="m in available('model').filter(
              (x) => x.model_type === 'asr',
            )"
            :key="m.id"
            :value="m.config_key"
          >
            {{ m.name }}
          </option>
        </BaseSelect></label
      >
      <p class="hint">
        模型决定下一步；以下限制只控制资源消耗。留空继承平台设置，护栏调用也累计计数。
      </p>
      <div class="form-grid three">
        <label v-for="[key, title] in budgets" :key="key"
          >{{ title
          }}<input
            type="number"
            min="0"
            :aria-label="title"
            :value="doc.budget?.[key] ?? ''"
            @input="
              update(
                'budget.' + key,
                ($event.target as HTMLInputElement).value === ''
                  ? undefined
                  : Number(($event.target as HTMLInputElement).value),
              )
            "
        /></label>
      </div>
    </fieldset>
  </details>
</template>

<style scoped>
.binding-card {
  cursor: default;
}
.binding-card label {
  display: flex;
  align-items: flex-start;
  flex-direction: row;
  gap: 10px;
  cursor: pointer;
  overflow-wrap: anywhere;
}
.binding-card .binding-option {
  margin: 10px 0 0 23px;
  color: var(--brand);
  font-size: 13px;
}
</style>
