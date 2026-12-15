import { ref } from "vue";
import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { act } from "./api";

// 防止重复提交和提交过程中卸载正在编辑的详情。新建成功后允许进入详情。
export function useSubmission() {
  const busy = ref(false);
  onBeforeRouteLeave(() => !busy.value);
  onBeforeRouteUpdate(
    (to, from) => !busy.value || (!from.query.id && !!to.query.id),
  );
  async function submit(action: () => Promise<void>) {
    if (busy.value) return;
    busy.value = true;
    try {
      await act(action);
    } finally {
      busy.value = false;
    }
  }
  return { busy, submit };
}
