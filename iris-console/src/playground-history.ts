/** Restore persisted conversation content; opening history never claims external delivery. */
export function restoreConversation(stored: any[], runs: any[]): any[] {
  const byRun = new Map(runs.map((r) => [r.id, r]));
  const delivered = new Set(
    stored.filter((m) => m.actor === "assistant").map((m) => m.run_id),
  );
  const lastInput = new Map<string, string>();
  for (const m of stored)
    if (m.run_id && m.actor !== "assistant") lastInput.set(m.run_id, m.id);
  const messages: any[] = [];
  for (const m of stored) {
    const r = byRun.get(m.run_id),
      output = r?.result || {};
    messages.push({
      id: m.id,
      run_id: m.run_id,
      role: m.actor === "assistant" ? "assistant" : "user",
      sender: m.sender_name || m.sender_id || "参与者",
      text: m.parts,
      ...(m.actor === "assistant"
        ? {
            reply_id: m.source_reply_id,
            result: output.result,
            status: r?.status,
          }
        : {}),
    });
    if (
      m.id === lastInput.get(m.run_id) &&
      !delivered.has(m.run_id) &&
      (output.reply !== undefined || output.result !== undefined)
    ) {
      messages.push({
        id: "generated:" + r.id,
        run_id: r.id,
        role: "assistant",
        text: output.reply,
        result: output.result,
        reply_id: output.reply_id,
        status: r.status,
        unconfirmed: !!output.reply_id,
      });
    }
  }
  return messages;
}
