<script lang="ts">
import createDOMPurify from "dompurify";
import { Marked } from "marked";

function literal(text: string) {
  return text
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;");
}

const markdown = new Marked({
  gfm: true,
  breaks: true,
  renderer: {
    html: ({ text }) => literal(text),
    // Keep external images opt-in, including while the URL is still streaming.
    image(token) {
      return this.link({
        ...token,
        type: "link",
        tokens: [
          { type: "text", raw: token.text, text: token.text || "查看图片" },
        ],
      });
    },
    checkbox: ({ checked }) => (checked ? "☑ " : "☐ "),
  },
});

// Isolate the link policy from other consumers such as Mermaid.
const purifier = createDOMPurify();
purifier.addHook("afterSanitizeAttributes", (node) => {
  if (node.tagName !== "A") return;
  if (!/^https?:\/\//i.test(node.getAttribute("href") || "")) {
    node.removeAttribute("href");
    return;
  }
  node.setAttribute("target", "_blank");
  node.setAttribute("rel", "noopener noreferrer");
});

function render(text: string) {
  try {
    return purifier.sanitize(markdown.parse(text, { async: false }), {
      ALLOWED_TAGS: [
        "p",
        "br",
        "hr",
        "h1",
        "h2",
        "h3",
        "h4",
        "h5",
        "h6",
        "strong",
        "em",
        "del",
        "blockquote",
        "ol",
        "ul",
        "li",
        "pre",
        "code",
        "a",
        "table",
        "thead",
        "tbody",
        "tr",
        "th",
        "td",
      ],
      ALLOWED_ATTR: ["href", "title", "start", "align"],
      ALLOW_DATA_ATTR: false,
      ALLOW_ARIA_ATTR: false,
    });
  } catch {
    return null;
  }
}
</script>

<script setup lang="ts">
import { computed } from "vue";

const props = defineProps<{ text: string }>();
const html = computed(() => render(props.text));
</script>

<template>
  <div v-if="html !== null" class="reply-markdown" v-html="html"></div>
  <template v-else>{{ text }}</template>
</template>

<style>
.reply-markdown {
  white-space: normal;
}
.reply-markdown :is(p, ul, ol, blockquote, pre, table, hr) {
  margin: 0.65em 0;
}
.reply-markdown :is(h1, h2, h3, h4, h5, h6) {
  margin: 1em 0 0.4em;
  font-size: 1em;
  line-height: 1.5;
  font-weight: 650;
}
.reply-markdown h1 {
  font-size: 1.3em;
}
.reply-markdown h2 {
  font-size: 1.15em;
}
.reply-markdown :is(ul, ol) {
  padding-left: 1.6em;
}
.reply-markdown li > :is(ul, ol) {
  margin: 0;
}
.reply-markdown blockquote {
  border-left: 3px solid var(--brand);
  padding-left: 0.85em;
  color: var(--muted);
}
.reply-markdown hr {
  border: 0;
  border-top: 1px solid var(--line);
}
.reply-markdown a[href] {
  color: var(--brand);
  text-decoration: underline;
  text-underline-offset: 3px;
}
.reply-markdown :not(pre) > code {
  padding: 2px 4px;
  background: var(--color-surface);
  border-radius: 4px;
}
.reply-markdown pre {
  padding: 12px;
  border-radius: var(--radius-control);
  background: var(--ink);
  color: var(--color-page);
  line-height: 1.6;
  white-space: pre;
  overflow-x: auto;
}
.reply-markdown table {
  display: block;
  overflow-x: auto;
  overflow-wrap: normal;
}
.reply-markdown :is(th, td) {
  padding: 6px 10px;
  border: 1px solid var(--line);
  background: var(--color-surface);
  font-size: 1em;
  min-width: 6em;
}
.reply-markdown th {
  background: var(--accent);
  color: var(--ink);
  font-weight: 600;
}
.reply-markdown > :first-child {
  margin-top: 0;
}
.reply-markdown > :last-child {
  margin-bottom: 0;
}
</style>
