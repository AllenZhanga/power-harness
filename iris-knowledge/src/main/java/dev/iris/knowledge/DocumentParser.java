package dev.iris.knowledge;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import org.apache.commons.csv.*;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xwpf.usermodel.*;

/** Bounded extraction. Tabular rows retain their headers and source positions in every chunk. */
public final class DocumentParser {
  public static final int MAX_CHUNKS = 5000, MAX_CHARS = 2_000_000;

  public record Chunk(String text, ObjectNode location) {}

  private final List<Chunk> chunks = new ArrayList<>();
  private int characters;
  private final int size, overlap;

  private DocumentParser(int size, int overlap) {
    this.size = size;
    this.overlap = overlap;
  }

  public static List<Chunk> parse(String filename, byte[] bytes, int size, int overlap) {
    if (size < 300 || size > 4000 || overlap < 0 || overlap >= size / 2)
      throw new Failure(422, "INVALID_CHUNK_OPTIONS", "分段长度为300–4000字符，重叠小于长度的一半");
    if (bytes.length == 0 || bytes.length > 10 * 1024 * 1024)
      throw new Failure(422, "DOCUMENT_SIZE", "文档需要为1字节至10MB");
    var parser = new DocumentParser(size, overlap);
    String extension = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    try {
      switch (extension) {
        case "txt", "md" -> parser.add(text(bytes), Json.obj("type", "text"), "");
        case "csv" -> parser.csv(bytes);
        case "xls", "xlsx" -> parser.excel(bytes);
        case "pdf" -> {
          try (var pdf = Loader.loadPDF(bytes)) {
            if (pdf.isEncrypted()) throw new Failure(422, "ENCRYPTED_DOCUMENT", "不支持加密PDF");
            if (pdf.getNumberOfPages() > 2000) throw limit();
            var stripper = new PDFTextStripper();
            for (int page = 1; page <= pdf.getNumberOfPages(); page++) {
              stripper.setStartPage(page);
              stripper.setEndPage(page);
              parser.add(stripper.getText(pdf), Json.obj("type", "pdf", "page", page), "");
            }
          }
        }
        case "docx" -> {
          try (var doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            int block = 0;
            for (var element : doc.getBodyElements()) {
              block++;
              if (element instanceof XWPFParagraph p)
                parser.add(p.getText(), Json.obj("type", "word", "block", block), "");
              else if (element instanceof XWPFTable t) {
                List<String> headers = null;
                int row = 0;
                for (var r : t.getRows()) {
                  row++;
                  var values = r.getTableCells().stream().map(XWPFTableCell::getText).toList();
                  if (headers == null) {
                    headers = values;
                    continue;
                  }
                  parser.row(
                      headers, values, Json.obj("type", "word_table", "block", block, "row", row));
                }
              }
            }
          }
        }
        case "doc" -> {
          try (var doc = new HWPFDocument(new ByteArrayInputStream(bytes));
              var extractor = new WordExtractor(doc)) {
            int paragraph = 0;
            for (var value : extractor.getParagraphText())
              parser.add(value, Json.obj("type", "word", "paragraph", ++paragraph), "");
          }
        }
        default ->
            throw new Failure(422, "DOCUMENT_FORMAT", "支持 PDF、Word、Markdown、TXT、CSV、XLS、XLSX");
      }
    } catch (Failure e) {
      throw e;
    } catch (Exception e) {
      throw new Failure(422, "DOCUMENT_PARSE_FAILED", "文档无法解析，请检查格式、密码或压缩文件限制");
    }
    if (parser.chunks.isEmpty()) throw new Failure(422, "DOCUMENT_EMPTY", "没有可索引文本；扫描件需要先进行OCR");
    return List.copyOf(parser.chunks);
  }

  static String text(byte[] bytes) throws CharacterCodingException {
    String value;
    if (bytes.length >= 2
        && ((bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe)
            || (bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff)))
      value = StandardCharsets.UTF_16.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    else {
      try {
        value = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      } catch (CharacterCodingException e) {
        value = Charset.forName("GB18030").newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      }
    }
    return value.startsWith("\ufeff") ? value.substring(1) : value;
  }

  private void csv(byte[] bytes) throws IOException {
    try (var reader = CSVFormat.DEFAULT.parse(new StringReader(text(bytes)))) {
      List<String> headers = null;
      for (var row : reader) {
        if (row.getRecordNumber() > 20000 || row.size() > 256) throw limit();
        var values = row.toList();
        if (values.stream().allMatch(String::isBlank)) continue;
        if (headers == null) {
          headers = values;
          continue;
        }
        row(
            headers,
            values,
            Json.obj("type", "csv", "record", row.getRecordNumber(), "header", headers));
      }
    }
  }

  private void excel(byte[] bytes) throws IOException {
    try (var book = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
      if (book.getNumberOfSheets() > 100) throw limit();
      var formatter = new DataFormatter(Locale.ROOT);
      formatter.setUseCachedValuesForFormulaCells(true);
      for (var sheet : book) {
        if (sheet.getLastRowNum() >= 20000) throw limit();
        List<String> headers = null;
        for (var row : sheet) {
          int columns = Math.max(0, row.getLastCellNum());
          if (columns > 256) throw limit();
          var values = new ArrayList<String>();
          for (int col = 0; col < columns; col++)
            values.add(formatter.formatCellValue(row.getCell(col)));
          if (values.stream().allMatch(String::isBlank)) continue;
          if (headers == null) {
            headers = values;
            continue;
          }
          row(
              headers,
              values,
              Json.obj(
                  "type",
                  "excel",
                  "sheet",
                  sheet.getSheetName(),
                  "row",
                  row.getRowNum() + 1,
                  "header",
                  headers));
        }
      }
    }
  }

  private void row(List<String> headers, List<String> values, ObjectNode location) {
    StringBuilder content = new StringBuilder();
    for (int i = 0; i < values.size(); i++) {
      String header =
          i < headers.size() && !headers.get(i).isBlank() ? headers.get(i) : "列" + (i + 1);
      if (!values.get(i).isBlank())
        content.append(header).append(": ").append(values.get(i)).append('\n');
    }
    // A repeated compact header preserves semantics even when a long row spans several chunks.
    String prefix = "字段: " + String.join(" | ", headers) + "\n";
    if (prefix.length() > size / 2) prefix = "";
    add(content.toString(), location, prefix);
  }

  private void add(String raw, ObjectNode location, String prefix) {
    String value = raw.replace("\u0000", "").strip();
    if (value.isEmpty()) return;
    characters += value.length();
    if (characters > MAX_CHARS) throw limit();
    int capacity = size - prefix.length(), start = 0;
    while (start < value.length()) {
      int end = Math.min(start + capacity, value.length());
      if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) end--;
      var position = location.deepCopy();
      position.put("start_char", start);
      position.put("end_char", end);
      chunks.add(new Chunk(prefix + value.substring(start, end), position));
      if (chunks.size() > MAX_CHUNKS) throw limit();
      if (end == value.length()) break;
      start = end - Math.min(overlap, capacity / 3);
      if (Character.isLowSurrogate(value.charAt(start))) start++;
    }
  }

  private static Failure limit() {
    return new Failure(422, "DOCUMENT_LIMIT", "文档超出处理上限：200万字符、5000分段、每表20000行/256列");
  }
}
