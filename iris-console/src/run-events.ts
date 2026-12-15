import { api } from "./api";

export interface RunEvent {
  event_seq: number;
  event_type: string;
  created_at: string;
  payload: Record<string, any>;
}

export async function runEvents(id: string) {
  const rows: RunEvent[] = [];
  let cursor = 0;
  for (;;) {
    const page = await api(
      "/runs/" + id + "/events" + (cursor ? "?cursor=" + cursor : ""),
    );
    rows.push(...page.items);
    if (page.items.length < 100 || !(page.next_cursor > cursor)) return rows;
    cursor = page.next_cursor;
  }
}
