<script setup lang="ts">
import { promptValue } from "../../dialogs";
import { computed } from "vue";
const props = defineProps<{
  modelValue: Record<string, any>;
  readonly?: boolean;
  title: string;
}>();
const emit = defineEmits<{ (e: "update:modelValue", value: any): void }>();
const fields = computed(
  () => Object.entries(props.modelValue?.properties || {}) as [string, any][],
);
function change(key: string, patch: any) {
  emit("update:modelValue", {
    ...props.modelValue,
    properties: {
      ...props.modelValue?.properties,
      [key]: { ...props.modelValue?.properties?.[key], ...patch },
    },
  });
}
function required(key: string, checked: boolean) {
  const values = (props.modelValue?.required || []).filter(
    (x: string) => x !== key,
  );
  if (checked) values.push(key);
  emit("update:modelValue", { ...props.modelValue, required: values });
}
async function add() {
  const key = await promptValue(
    "添加字段",
    "字段名",
    "使用接口定义的字段名，例如 order_id。",
  );
  if (!key || props.modelValue?.properties?.[key]) return;
  emit("update:modelValue", {
    type: "object",
    ...props.modelValue,
    properties: { ...props.modelValue?.properties, [key]: { type: "string" } },
  });
}
function remove(key: string) {
  const properties = { ...props.modelValue.properties };
  delete properties[key];
  emit("update:modelValue", {
    ...props.modelValue,
    properties,
    required: (props.modelValue.required || []).filter(
      (x: string) => x !== key,
    ),
  });
}
</script>
<template>
  <section class="schema-fields">
    <div class="section-title">
      <h3>{{ title }}</h3>
      <BaseButton
        v-if="!readonly && (!modelValue?.type || modelValue.type === 'object')"
        type="button"
        class="small"
        @click="add"
        ><AppIcon name="plus" :size="15" />添加字段</BaseButton
      >
    </div>
    <p v-if="!fields.length" class="hint">
      尚无字段。复杂结构可在下方 JSON 中设置。
    </p>
    <div v-for="[key, field] in fields" :key="key" class="schema-row">
      <code>{{ key }}</code><label
        ><span class="sr-only">{{ key }} 类型</span
        ><BaseSelect
          :aria-label="key + ' 类型'"
          :disabled="readonly"
          :value="field.type || ''"
          @change="
            change(key, { type: ($event.target as HTMLSelectElement).value })
          "
        >
          <option
            v-if="
              ![
                'string',
                'number',
                'integer',
                'boolean',
                'object',
                'array',
              ].includes(field.type)
            "
            :value="field.type || ''"
          >
            {{ field.type || "自定义" }}
          </option>
          <option
            v-for="t in [
              'string',
              'number',
              'integer',
              'boolean',
              'object',
              'array',
            ]"
            :value="t"
          >
            {{ t }}
          </option>
        </BaseSelect></label
      ><input
        :disabled="readonly"
        :aria-label="key + '说明'"
        :value="field.description || ''"
        placeholder="字段说明"
        @input="
          change(key, {
            description: ($event.target as HTMLInputElement).value,
          })
        "
      /><label class="check-label"
        ><input
          :disabled="readonly"
          type="checkbox"
          :checked="modelValue.required?.includes(key)"
          @change="required(key, ($event.target as HTMLInputElement).checked)"
        />必填</label
      ><BaseButton
        v-if="!readonly"
        class="icon-button"
        type="button"
        :aria-label="'删除字段 ' + key"
        @click="remove(key)"
        ><AppIcon name="close" :size="16"
      /></BaseButton>
    </div>
    <details>
      <summary>完整 JSON Schema</summary>
      <JsonEditor
        :model-value="JSON.stringify(modelValue || {}, null, 2)"
        :readonly="readonly"
        :rows="7"
        @update:model-value="
          (v: string) => {
            try {
              emit('update:modelValue', JSON.parse(v));
            } catch {}
          }
        "
      />
    </details>
  </section>
</template>
