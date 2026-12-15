export const checks: Record<string, string> = {
  chat: "普通对话",
  stream: "流式增量",
  json: "JSON 输出",
  tool: "单次工具调用",
  sequential: "连续工具调用",
  parallel: "同轮多工具",
  vision: "图片理解",
  vision_tool: "图片与工具",
  long_input: "长输入",
};
export function gaps(items: any[]) {
  return (items || [])
    .map(
      (item) =>
        (checks[item.check] || item.check) +
        (item.status === "failed" ? "失败" : "未测"),
    )
    .join("、");
}
