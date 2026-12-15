import { onUnmounted, ref } from "vue";

// Include phones rotated to landscape, without switching short desktop windows.
const phone = window.matchMedia(
  "(max-width: 760px), (max-width: 1024px) and (max-height: 500px) and (pointer: coarse)",
);
export const mobile = ref(phone.matches);

export function useViewport() {
  const viewport = window.visualViewport;
  const style = document.documentElement.style;
  function update() {
    mobile.value = phone.matches;
    // A keyboard may shrink only the visual viewport. Never resize on pinch zoom.
    if (phone.matches && viewport && viewport.scale === 1) {
      style.setProperty("--visible-height", viewport.height + "px");
      style.setProperty("--visible-top", viewport.offsetTop + "px");
    } else {
      style.removeProperty("--visible-height");
      style.removeProperty("--visible-top");
    }
  }
  update();
  phone.addEventListener("change", update);
  viewport?.addEventListener("resize", update);
  viewport?.addEventListener("scroll", update);
  onUnmounted(() => {
    phone.removeEventListener("change", update);
    viewport?.removeEventListener("resize", update);
    viewport?.removeEventListener("scroll", update);
  });
}
