package dev.iris.core;

import dev.iris.api.Json;

/** Extract only reply text from unfinished respond arguments, including text content parts. */
public final class ReplyStreamDecoder {
  private String source = "", emitted = "";

  public String accept(String delta) {
    source += delta;
    String text = prefix(source);
    if (!text.startsWith(emitted)) return "";
    String next = text.substring(emitted.length());
    emitted = text;
    return next;
  }

  static String prefix(String value) {
    int pos = field(value, "reply");
    if (pos < 0) return "";
    if (value.charAt(pos) == '"') return string(value, pos).text();
    if (value.charAt(pos) != '[') return "";
    StringBuilder out = new StringBuilder();
    for (int i = pos + 1; i < value.length(); ) {
      char ch = value.charAt(i);
      if (Character.isWhitespace(ch) || ch == ',') {
        i++;
        continue;
      }
      if (ch != '{') break;
      int end = objectEnd(value, i);
      String part = value.substring(i, end < 0 ? value.length() : end + 1);
      int type = field(part, "type"), text = field(part, "text");
      if (type >= 0 && text >= 0) {
        var decodedType = string(part, type);
        if (decodedType.complete() && decodedType.text().equals("text"))
          out.append(string(part, text).text());
      }
      if (end < 0) break;
      i = end + 1;
    }
    return out.toString();
  }

  private static int objectEnd(String value, int start) {
    int depth = 0;
    boolean quoted = false, escaped = false;
    for (int i = start; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (quoted) {
        if (escaped) escaped = false;
        else if (ch == '\\') escaped = true;
        else if (ch == '"') quoted = false;
      } else if (ch == '"') quoted = true;
      else if (ch == '{') depth++;
      else if (ch == '}' && --depth == 0) return i;
    }
    return -1;
  }

  private static int field(String value, String wanted) {
    int depth = 0;
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch == '{' || ch == '[') depth++;
      else if (ch == '}' || ch == ']') depth--;
      else if (ch == '"') {
        int start = i++;
        boolean escaped = false, complete = false;
        for (; i < value.length(); i++) {
          char c = value.charAt(i);
          if (escaped) escaped = false;
          else if (c == '\\') escaped = true;
          else if (c == '"') {
            complete = true;
            break;
          }
        }
        if (!complete) return -1;
        if (depth == 1 && Json.parse(value.substring(start, i + 1)).asText().equals(wanted)) {
          int pos = i + 1;
          while (pos < value.length() && Character.isWhitespace(value.charAt(pos))) pos++;
          if (pos >= value.length() || value.charAt(pos++) != ':') continue;
          while (pos < value.length() && Character.isWhitespace(value.charAt(pos))) pos++;
          return pos < value.length() ? pos : -1;
        }
      }
    }
    return -1;
  }

  private record Text(String text, boolean complete) {}

  private static Text string(String value, int pos) {
    if (value.charAt(pos) != '"') return new Text("", false);
    StringBuilder out = new StringBuilder();
    for (pos++; pos < value.length(); pos++) {
      char ch = value.charAt(pos);
      if (ch == '"') return new Text(clean(out.toString()), true);
      if (ch == '\\') {
        if (++pos >= value.length()) break;
        switch (value.charAt(pos)) {
          case '"', '\\', '/' -> out.append(value.charAt(pos));
          case 'n' -> out.append('\n');
          case 'r' -> out.append('\r');
          case 't' -> out.append('\t');
          case 'b' -> out.append('\b');
          case 'f' -> out.append('\f');
          case 'u' -> {
            if (pos + 4 >= value.length()) return new Text(clean(out.toString()), false);
            try {
              out.append((char) Integer.parseInt(value.substring(pos + 1, pos + 5), 16));
              pos += 4;
            } catch (NumberFormatException ex) {
              return new Text(clean(out.toString()), false);
            }
          }
          default -> {
            return new Text(clean(out.toString()), false);
          }
        }
      } else out.append(ch);
    }
    return new Text(clean(out.toString()), false);
  }

  private static String clean(String value) {
    return !value.isEmpty() && Character.isHighSurrogate(value.charAt(value.length() - 1))
        ? value.substring(0, value.length() - 1)
        : value;
  }
}
