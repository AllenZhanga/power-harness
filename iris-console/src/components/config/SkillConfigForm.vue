<script setup lang="ts">
import { ref, watch } from "vue";
import JsonObjectField from "./JsonObjectField.vue";
const problem = defineModel<string>("problem", { default: "" });
const invalid = ref(false),
  invalidTests = ref(false);
watch(
  [invalid, invalidTests],
  ([collection, tests]) =>
    (problem.value = collection ? "信息收集规则" : tests ? "随包用例" : ""),
);

import { promptValue } from "../../dialogs";
import { useDocument } from "./useDocument";
const props = defineProps<{ modelValue: string; readonly: boolean }>(),
  emit = defineEmits<{ (e: "update:modelValue", v: string): void }>();
const { doc, update } = useDocument(props, emit);
async function addResource() {
  const path = await promptValue(
    "添加资料",
    "资料路径",
    "填写包内相对路径，例如 references/guide.md。",
  );
  if (!path || path in (doc.value.resources || {})) return;
  update("resources", { ...doc.value.resources, [path]: "" });
}
function removeResource(path: string) {
  const resources = { ...doc.value.resources };
  delete resources[path];
  update("resources", resources);
}
</script>
<template>
  <fieldset :disabled="readonly" class="config-form form-stack">
    <div class="form-grid">
      <label
        >Skill 名称<input
          :value="doc.name || ''"
          @input="
            update('name', ($event.target as HTMLInputElement).value)
          " /></label
      ><label
        >适用场景<textarea
          rows="3"
          :value="doc.description || ''"
          @input="
            update('description', ($event.target as HTMLInputElement).value)
          "
        />
      </label>
    </div>
    <div class="form-grid">
      <label
        >何时使用<textarea
          rows="2"
          maxlength="500"
          :value="doc.when_to_use || ''"
          @input="
            update('when_to_use', ($event.target as HTMLTextAreaElement).value)
          "
        />
      </label>
      <label
        >何时排除<textarea
          rows="2"
          maxlength="500"
          :value="doc.avoid_when || ''"
          @input="
            update('avoid_when', ($event.target as HTMLTextAreaElement).value)
          "
        />
      </label>
    </div>
    <label
      >所需工具<input
        :value="
          Array.isArray(doc.required_tools) ? doc.required_tools.join(', ') : ''
        "
        placeholder="多个工具用逗号分隔，可指定版本，如 lookup@1.0"
        @change="
          update(
            'required_tools',
            ($event.target as HTMLInputElement).value
              .split(/[,，]/)
              .map((x) => x.trim())
              .filter(Boolean),
          )
        "
    /></label>
    <label
      >指令正文（Markdown）<textarea
        :value="doc.instructions || ''"
        rows="7"
        @input="
          update('instructions', ($event.target as HTMLTextAreaElement).value)
        "
      ></textarea>
    </label>
    <section>
      <div class="section-title">
        <h3>示例、参考资料与模板</h3>
        <BaseButton
          v-if="!readonly"
          class="small"
          type="button"
          @click="addResource"
          ><AppIcon name="plus" :size="15" />添加资料</BaseButton
        >
      </div>
      <p v-if="!Object.keys(doc.resources || {}).length" class="hint">
        可添加文本资料，模型按需读取。
      </p>
      <details v-for="(content, path) in doc.resources || {}" :key="path">
        <summary>{{ path }}</summary>
        <textarea
          :aria-label="String(path)"
          :value="content"
          rows="8"
          @input="
            update('resources', {
              ...doc.resources,
              [path]: ($event.target as HTMLTextAreaElement).value,
            })
          "
        /><BaseButton
          v-if="!readonly"
          class="small danger"
          type="button"
          @click="removeResource(String(path))"
          >删除资料</BaseButton
        >
      </details>
    </section>
    <p class="hint">
      resources 使用包内相对路径为键、文本内容为值。模型可以单独加载方法，
      也可以直接读取已知路径的资料。包内脚本不会执行。
    </p>
    <p class="hint">
      按事实键设置来源和条件。例如
      {"version":{"source":"设备查询","when":{"type":"车机"}}}。required 默认为
      true。
    </p>
    <JsonObjectField
      v-model:invalid="invalid"
      label="信息收集规则 JSON"
      :rows="6"
      :value="doc.collection"
      @change="(v) => update('collection', v)"
    />
    <p class="hint">
      用例按名称分组，包含 steps、可选的 simulation 和 expected。发布并绑定
      Agent 后可独立试跑。预期结果只用于评分。
    </p>
    <JsonObjectField
      v-model:invalid="invalidTests"
      label="随包用例 JSON"
      :rows="6"
      :value="doc.tests"
      @change="(v) => update('tests', v)"
    />
  </fieldset>
</template>
