import { ref } from "vue";
export const identity = ref<any>(null);
export function can(grant: string) {
  const grants: string[] = identity.value?.grants || [];
  return (
    grants.includes("*") ||
    grants.includes(grant) ||
    grants.some((g) => g.startsWith(grant + ":"))
  );
}
export function canConfigure() {
  return can("config.read") && can("config.write");
}
export function canDebug() {
  return can("history.manage") && can("history.read") && can("config.read");
}
export const csrf = ref("");
export const notice = ref("");
export const error = ref("");
export const authExpired = ref(false);
export class ApiError extends Error {
  constructor(
    public status: number,
    public code: string,
    message: string,
  ) {
    super(message);
  }
}
export async function api(
  path: string,
  method = "GET",
  body?: unknown,
  idempotencyKey?: string,
): Promise<any> {
  const headers: Record<string, string> = {};
  if (method !== "GET") {
    headers["X-CSRF-Token"] = csrf.value;
    headers["Idempotency-Key"] = idempotencyKey || crypto.randomUUID();
  }
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const res = await fetch("/admin/v1" + path, {
    method,
    headers,
    credentials: "same-origin",
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const data = await res.json();
  if (!res.ok) {
    if (res.status === 401 && path !== "/auth/login") authExpired.value = true;
    const e = new ApiError(
      res.status,
      data.error?.code || "REQUEST_FAILED",
      data.error?.message || "请求失败",
    );
    throw e;
  }
  return data;
}
export async function uploadMedia(file: File) {
  const mime = file.name.toLowerCase().endsWith(".zip")
    ? "application/zip"
    : file.type || "text/plain";
  const upload = await api("/media/uploads", "POST", {
    filename: file.name,
    mime_type: mime,
    size_bytes: file.size,
    temporary: true,
  });
  try {
    const response = await fetch(
      `/admin/v1/media/uploads/${upload.upload_id}/content`,
      {
        method: "PUT",
        credentials: "same-origin",
        headers: {
          "Content-Type": "application/octet-stream",
          "X-CSRF-Token": csrf.value,
        },
        body: file,
      },
    );
    if (!response.ok) {
      const body = await response.json();
      throw new ApiError(
        response.status,
        body.error?.code || "UPLOAD_FAILED",
        body.error?.message || "文件上传失败",
      );
    }
    return await api(`/media/uploads/${upload.upload_id}/complete`, "POST");
  } catch (e) {
    await api(
      `/media/${upload.resource_ref}?expected_status=uploading`,
      "DELETE",
    ).catch(() => {});
    throw e;
  }
}
export async function act(fn: () => Promise<void>) {
  error.value = "";
  notice.value = "";
  try {
    await fn();
  } catch (e) {
    error.value = e instanceof Error ? e.message : "操作失败";
  }
}
export const pretty = (data: unknown) => JSON.stringify(data, null, 2);
export const time = (s: string) =>
  s
    ? new Date(s.replace(" ", "T") + "Z").toLocaleString("zh-CN", {
        hour12: false,
      })
    : "—";
const statusLabels: Record<string, string> = {
  queued: "排队中",
  running: "处理中",
  needs_input: "等待补充",
  needs_action: "等待动作",
  awaiting_approval: "待审批",
  requested: "待执行",
  executing: "执行中",
  expired: "已过期",
  rejected: "已拒绝",
  completed: "已完成",
  failed: "失败",
  cancelled: "已取消",
  limit_reached: "达到上限",
  handoff: "转人工",
  published: "已发布",
  draft: "草稿",
  active: "启用",
  revoked: "已撤销",
  succeeded: "成功",
  unknown: "待核实",
};
export const statusLabel = (s: string) => statusLabels[s] || s;
