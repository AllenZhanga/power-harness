import BackToList from "./components/BackToList.vue";
import ResourceRow from "./components/ResourceRow.vue";
import BaseDrawer from "./components/BaseDrawer.vue";
import BaseModal from "./components/BaseModal.vue";
import BaseSelect from "./components/BaseSelect.vue";
import { createApp } from "vue";
import { createRouter, createWebHistory } from "vue-router";
import App from "./App.vue";
import AppIcon from "./components/AppIcon.vue";
import Workbench from "./Workbench.vue";
import Configs from "./Configs.vue";
import Runs from "./Runs.vue";
import IdentityCenter from "./IdentityCenter.vue";
import Apps from "./Apps.vue";
import Tests from "./Tests.vue";
import ApiDocs from "./ApiDocs.vue";
import ApiDebug from "./ApiDebug.vue";
import Knowledge from "./Knowledge.vue";
import "./theme.css";
import "./style.css";
import "./mobile.css";
import BaseButton from "./components/BaseButton.vue";
import PageHeader from "./components/PageHeader.vue";
import StatusBadge from "./components/StatusBadge.vue";
import JsonEditor from "./components/JsonEditor.vue";
import EmptyState from "./components/EmptyState.vue";
const router = createRouter({
  history: createWebHistory("/console/"),
  scrollBehavior(to, from, savedPosition) {
    return (
      savedPosition ||
      (to.path !== from.path ||
      (to.path !== "/runs" && !!(to.query.id || to.query.create))
        ? { top: 0 }
        : false)
    );
  },
  routes: [
    { path: "/", component: Workbench },
    { path: "/playground", redirect: "/" },
    { path: "/configs", component: Configs },
    { path: "/knowledge", component: Knowledge },
    { path: "/runs", component: Runs },
    { path: "/apps", component: Apps },
    { path: "/identity", component: IdentityCenter },
    { path: "/chat", redirect: { path: "/", query: {}, hash: "" } },
    { path: "/tests", component: Tests },
    { path: "/api", component: ApiDocs },
    { path: "/api-debug", component: ApiDebug },
  ],
});
const app = createApp(App);
app
  .component("BackToList", BackToList)
  .component("BaseSelect", BaseSelect)
  .component("BaseModal", BaseModal)
  .component("BaseDrawer", BaseDrawer)
  .component("ResourceRow", ResourceRow)
  .component("AppIcon", AppIcon)
  .component("BaseButton", BaseButton)
  .component("PageHeader", PageHeader)
  .component("StatusBadge", StatusBadge)
  .component("JsonEditor", JsonEditor)
  .component("EmptyState", EmptyState);
app.use(router).mount("#app");
