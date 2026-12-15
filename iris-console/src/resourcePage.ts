import { computed, nextTick, watch } from "vue";
import {
  onBeforeRouteLeave,
  onBeforeRouteUpdate,
  useRouter,
  useRoute,
} from "vue-router";
import { confirmAction } from "./dialogs";

export function useResourcePage(hasChanges: () => boolean = () => false) {
  const route = useRoute(),
    router = useRouter();
  const id = computed(() =>
    typeof route.query.id === "string" ? route.query.id : "",
  );
  const isNew = computed(() => route.query.create === "1");
  const inDetail = computed(() => !!id.value || isNew.value);
  function listQuery() {
    const { id, create, ...rest } = route.query;
    return rest;
  }
  function open(id: string) {
    return router.push({ query: { ...listQuery(), id } });
  }
  function createPage() {
    return router.push({ query: { ...listQuery(), create: "1" } });
  }
  function created(id: string) {
    return router.replace({ query: { ...listQuery(), id } });
  }
  function back() {
    const target = { path: route.path, query: listQuery() };
    if (window.history.state?.back === router.resolve(target).fullPath)
      router.back();
    else router.replace(target);
  }
  function canLeave() {
    return (
      !hasChanges() ||
      confirmAction(
        "放弃未保存的修改？",
        "离开后，本次未保存的内容会丢失。",
        "放弃修改",
      )
    );
  }
  onBeforeRouteLeave(canLeave);
  onBeforeRouteUpdate((to, from) => {
    if (["id", "kind", "create"].some((k) => to.query[k] !== from.query[k]))
      return canLeave();
  });
  let trigger: HTMLElement | null = null;
  watch(inDetail, async (show) => {
    if (show) trigger = document.activeElement as HTMLElement;
    await nextTick();
    if (!show && trigger?.isConnected) trigger.focus({ preventScroll: true });
    if (show)
      document
        .querySelector<HTMLElement>(".back-to-list")
        ?.focus({ preventScroll: true });
  });
  return { id, isNew, inDetail, open, back, createPage, created, canLeave };
}
