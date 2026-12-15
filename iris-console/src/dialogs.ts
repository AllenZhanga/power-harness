import { shallowRef } from "vue";
interface Question {
  title: string;
  message: string;
  confirm: string;
  danger?: boolean;
  input?: string;
}
export const dialog = shallowRef<
  (Question & { resolve: (answer: string | null) => void }) | null
>(null);
function ask(question: Question) {
  return new Promise<string | null>((resolve) => {
    dialog.value?.resolve(null);
    dialog.value = { ...question, resolve };
  });
}
export async function confirmAction(
  title: string,
  message: string,
  confirm: string,
  danger = true,
) {
  return (await ask({ title, message, confirm, danger })) !== null;
}
export function promptValue(title: string, input: string, message: string) {
  return ask({ title, input, message, confirm: "添加" });
}
