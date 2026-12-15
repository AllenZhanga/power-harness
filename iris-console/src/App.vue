<script setup lang="ts">
import { useViewport } from "./viewport";
import DialogHost from "./components/DialogHost.vue";
import { ref, onMounted, watch, computed, onUnmounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  can,
  canConfigure,
  identity,
  api,
  csrf,
  error,
  notice,
  act,
  authExpired,
} from "./api";
useViewport();
const ready = ref(false),
  logged = ref(false),
  password = ref(""),
  busy = ref(false);
const route = useRoute(),
  router = useRouter();
const username = ref("admin"),
  tenant = ref("default"),
  options = ref({ multi: false, enabled: false });
function enter(s: any) {
  identity.value = s;
  csrf.value = s.csrf_token;
  authExpired.value = false;
  if (!visible(route.path)) router.replace(startPath.value);
  logged.value = true;
}
const menuOpen = ref(false);
const screen = window.matchMedia("(max-width: 1024px)");
const narrow = ref(screen.matches);
function resize() {
  narrow.value = screen.matches;
  menuOpen.value = false;
}
screen.addEventListener("change", resize);
onUnmounted(() => screen.removeEventListener("change", resize));
type Link = { path: string; icon: string; label: string };
const management: Link[] = [
  { path: "/identity", icon: "members", label: "成员与权限" },
  { path: "/apps", icon: "apps", label: "应用与密钥" },
  { path: "/api-debug", icon: "code", label: "API 调试" },
  { path: "/api", icon: "file", label: "API 文档" },
  { path: "/configs?kind=model", icon: "model", label: "模型服务" },
  { path: "/configs?kind=workspace", icon: "workspace", label: "默认配置" },
  { path: "/configs?kind=policy", icon: "policy", label: "高级策略" },
];
function visible(path: string) {
  switch (path.split("?")[0]) {
    case "/":
      return can("overview.read") || can("history.manage");
    case "/identity":
      return can("audit.read");
    case "/configs":
      return canConfigure();
    case "/knowledge":
      return can("knowledge.manage");
    case "/runs":
      return can("history.read");
    case "/tests":
      return can("test.manage");
    case "/api":
    case "/api-debug":
    case "/apps":
      return can("app.manage");
    default:
      return false;
  }
}
const nav = computed(() =>
  [
    { path: "/", icon: "overview", label: "工作台" },
    {
      path: visible("/configs") ? "/configs?kind=agent" : "/tests",
      icon: "agent",
      label: "Agent",
    },
    { path: "/knowledge", icon: "knowledge", label: "知识库" },
    { path: "/configs?kind=tool", icon: "tool", label: "工具与技能" },
    { path: "/runs", icon: "runs", label: "运行记录" },
  ].filter((item) => visible(item.path)),
);
const settings = computed(() =>
  management.filter((item) => visible(item.path)),
);
const startPath = computed(
  () => nav.value[0]?.path ?? settings.value[0]?.path ?? "/",
);
const unregister = router.beforeEach((to) => {
  if (logged.value && !visible(to.path) && to.fullPath !== startPath.value)
    return startPath.value;
});
onUnmounted(unregister);

// Keep the last workbench link within this login only, including browser back/forward.
const workbench = ref("/");
watch([logged, () => route.fullPath], ([active, path], [wasLoggedIn]) => {
  if (!active && wasLoggedIn) {
    workbench.value = "/";
    menuOpen.value = false;
    if (route.path === "/" && route.query.session) router.replace("/");
  } else if (active && route.path === "/" && can("history.manage"))
    workbench.value = path;
});
const activePath = computed(() => {
  if (route.path === "/tests" && visible("/configs"))
    return "/configs?kind=agent";
  if (route.path !== "/configs") return route.path;
  const kind = route.query.kind;
  if (kind === "skill") return "/configs?kind=tool";
  return "/configs?kind=" + (kind && kind !== "all" ? kind : "agent");
});
const currentLabel = computed(() =>
  route.path === "/tests"
    ? "测试用例"
    : [...nav.value, ...settings.value].find((x) => x.path === activePath.value)
        ?.label || "工作空间",
);
watch(
  () => route.fullPath,
  () => (menuOpen.value = false),
);
onMounted(async () => {
  try {
    options.value = await api("/auth/oidc/options");
    const s = await api("/auth/session");
    enter(s);
  } catch {
  } finally {
    ready.value = true;
  }
});
async function login() {
  busy.value = true;
  await act(async () => {
    const s = await api("/auth/login", "POST", {
      username: username.value,
      tenant: tenant.value,
      password: password.value,
    });
    password.value = "";
    enter(s);
  });
  busy.value = false;
}
async function logout() {
  await act(async () => {
    await api("/auth/logout", "POST");
    logged.value = false;
    identity.value = null;
    password.value = "";
    csrf.value = "";
  });
}
watch(authExpired, (expired) => {
  if (expired) {
    logged.value = false;
    identity.value = null;
    password.value = "";
    csrf.value = "";
  }
});
watch(
  () => route.path,
  () => {
    error.value = "";
    notice.value = "";
  },
);
</script>
<template>
  <div v-if="!ready" class="boot">正在连接 PowerHarness…</div>
  <div v-else-if="!logged" class="login-page">
    <div class="login-art">
      <div class="brand">
        <img src="/brand/iris-mark.png" alt="" />
        <div>PowerHarness<span>Agent Workspace</span></div>
      </div>
      <div>
        <span class="eyebrow">UNDERSTAND. REMEMBER. ACT.</span>
        <h1>把每一次对话，<br />接着做下去。</h1>
        <p>持续记忆，灵活调用，清楚地看见每一步。</p>
        <img class="login-symbol" src="/brand/iris-mark.png" alt="PowerHarness 标识" />
      </div>
      <small>PowerHarness · Agent Workspace</small>
    </div>
    <form class="login-form" @submit.prevent="login">
      <span class="eyebrow">WORKSPACE ACCESS</span>
      <h2>欢迎回来</h2>
      <p class="muted">登录后进入已授权的工作空间。</p>
      <label v-if="options.multi"
        >租户标识<input v-model.trim="tenant" required
      /></label>
      <label
        >账号<input
          v-model.trim="username"
          required
          autocomplete="username" /></label
      ><label
        >密码<input
          v-model="password"
          type="password"
          placeholder="输入密码"
          autocomplete="current-password"
          required
      /></label>
      <p v-if="error" role="alert" class="error inline">{{ error }}</p>
      <BaseButton class="primary" :disabled="busy">{{
        busy ? "正在登录…" : "进入工作台"
      }}</BaseButton>
      <a
        class="button"
        v-if="options.enabled"
        :href="'/admin/v1/auth/oidc/start?tenant=' + encodeURIComponent(tenant)"
        >企业单点登录</a
      >
    </form>
  </div>
  <div v-else-if="!nav.length && !settings.length" class="boot">
    <EmptyState
      icon="shield"
      title="暂无可用的管理功能"
      description="当前账号没有控制台访问权限。如需管理工作空间，请联系管理员。"
    >
      <p v-if="error" role="alert">{{ error }}</p>
      <BaseButton @click="logout">退出登录</BaseButton>
    </EmptyState>
  </div>
  <div v-else class="shell">
    <DialogHost />
    <component
      :is="narrow ? 'BaseDrawer' : 'aside'"
      v-bind="
        narrow
          ? {
              title: '工作空间',
              compact: true,
              modelValue: menuOpen,
              'onUpdate:modelValue': (value: boolean) => (menuOpen = value),
            }
          : { class: 'sidebar' }
      "
    >
      <div class="nav-content">
        <RouterLink
          class="brand"
          :to="startPath === '/' ? workbench : startPath"
          aria-label="PowerHarness 工作空间"
          ><img src="/brand/iris-mark.png" alt="" />
          <div>PowerHarness<span>Agent Workspace</span></div></RouterLink
        >
        <div class="workspace">
          <AppIcon name="resources" />
          <div>
            {{ identity.tenant_name }}<small>{{ identity.environment }}</small>
          </div>
          <span class="tiny">{{ identity.edition }}</span>
        </div>
        <nav
          aria-label="主导航"
          @click="($event.target as Element).closest('a') && (menuOpen = false)"
        >
          <RouterLink
            v-for="item in nav"
            :key="item.path"
            :to="item.path === '/' ? workbench : item.path"
            :class="{ selected: activePath === item.path }"
            :aria-current="activePath === item.path ? 'page' : 'false'"
            ><AppIcon :name="item.icon" /><span>{{
              item.label
            }}</span></RouterLink
          >
          <details
            v-if="settings.length"
            class="nav-group"
            :open="settings.some((x) => x.path === activePath) || undefined"
          >
            <summary>
              <AppIcon name="settings" /><span>系统管理</span
              ><AppIcon name="down" :size="14" />
            </summary>
            <RouterLink
              v-for="item in settings"
              :key="item.path"
              :to="item.path"
              :class="{ selected: activePath === item.path }"
              :aria-current="activePath === item.path ? 'page' : 'false'"
              ><AppIcon :name="item.icon" :size="17" /><span>{{
                item.label
              }}</span></RouterLink
            >
          </details>
        </nav>
        <div class="sidebar-bottom">
          <div class="avatar">{{ identity.username[0].toUpperCase() }}</div>
          <div>
            {{ identity.username
            }}<small
              >{{ identity.tenant_name }} · {{ identity.environment }}</small
            >
          </div>
          <BaseButton
            class="icon-button"
            @click="logout"
            title="退出登录"
            aria-label="退出登录"
            ><AppIcon name="logout"
          /></BaseButton>
        </div>
      </div>
    </component>
    <div class="main-shell">
      <header class="topbar">
        <div class="breadcrumb">
          <BaseButton
            class="icon-button mobile-menu"
            @click="menuOpen = !menuOpen"
            aria-label="打开导航"
            :aria-expanded="menuOpen"
            ><AppIcon name="menu" /></BaseButton
          ><span class="muted">工作空间</span><span class="muted">/</span
          ><strong>{{ currentLabel }}</strong>
        </div>
        <div id="mobile-workbench"></div>
        <div>
          <span class="connection-dot"></span> 工作空间已连接
          <span class="version">v0.1.4</span>
        </div>
      </header>
      <div v-if="error" role="alert" class="toast error">
        {{ error
        }}<BaseButton @click="error = ''" aria-label="关闭错误"
          ><AppIcon name="close" :size="16"
        /></BaseButton>
      </div>
      <div v-if="notice" role="status" class="toast success">
        {{ notice
        }}<BaseButton @click="notice = ''" aria-label="关闭提示"
          ><AppIcon name="close" :size="16"
        /></BaseButton>
      </div>
      <main><RouterView v-if="visible(route.path)" /></main>
      <footer>PowerHarness · 让能力随需生长<span>Agent Workspace</span></footer>
    </div>
  </div>
</template>
