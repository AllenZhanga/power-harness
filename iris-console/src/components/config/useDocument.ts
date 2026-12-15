import { computed } from "vue";
import { selectReference } from "../../agent-capabilities";
export function useDocument(
  props: { modelValue: string },
  emit: (event: "update:modelValue", value: string) => void,
) {
  const doc = computed<Record<string, any>>(() => {
    try {
      return JSON.parse(props.modelValue);
    } catch {
      return {};
    }
  });
  function update(path: string, value: unknown) {
    const next = JSON.parse(JSON.stringify(doc.value));
    const keys = path.split(".");
    let current = next;
    for (const key of keys.slice(0, -1)) {
      if (typeof current[key] !== "object" || current[key] === null)
        current[key] = {};
      current = current[key];
    }
    current[keys.at(-1)!] = value;
    emit("update:modelValue", JSON.stringify(next, null, 2));
  }
  function toggle(field: string, value: string, checked: boolean) {
    update(field, selectReference(doc.value[field] || [], value, checked));
  }
  return { doc, update, toggle };
}
