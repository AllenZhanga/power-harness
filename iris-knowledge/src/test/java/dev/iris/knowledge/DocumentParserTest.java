package dev.iris.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import java.io.*;
import java.nio.charset.*;
import java.util.*;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

class DocumentParserTest {
  @Test
  void csvRetainsHeadersQuotedFieldsNewlinesBomAndChineseEncoding() {
    String csv = "\ufeff型号,故障,处理说明\r\nX200,E102,\"断电,检查滤网\n不要自行拆机\"\r\nX300,E201,请联系服务站\r\n";
    var chunks = DocumentParser.parse("资料.csv", csv.getBytes(StandardCharsets.UTF_8), 1200, 120);
    assertEquals(2, chunks.size());
    assertTrue(chunks.getFirst().text().contains("处理说明: 断电,检查滤网\n不要自行拆机"));
    assertEquals(2, chunks.getFirst().location().path("record").asInt());
    var gb =
        DocumentParser.parse(
            "资料.csv", "型号,说明\nX200,断电检查".getBytes(Charset.forName("GB18030")), 1200, 120);
    assertTrue(gb.getFirst().text().contains("说明: 断电检查"));
  }

  @Test
  void xlsAndXlsxPreserveSheetsColumnsFormattedValuesAndCachedFormulas() throws Exception {
    for (Workbook workbook : List.of(new HSSFWorkbook(), new XSSFWorkbook())) {
      try (workbook;
          var out = new ByteArrayOutputStream()) {
        var sheet = workbook.createSheet("售后资料");
        var head = sheet.createRow(0);
        head.createCell(0).setCellValue("型号");
        head.createCell(1).setCellValue("工时");
        head.createCell(2).setCellValue("缓存公式");
        var row = sheet.createRow(1);
        row.createCell(0).setCellValue("X200");
        row.createCell(1).setCellValue(12.5);
        row.createCell(2).setCellFormula("2+3");
        workbook.getCreationHelper().createFormulaEvaluator().evaluateFormulaCell(row.getCell(2));
        var second = workbook.createSheet("限制说明");
        second.createRow(0).createCell(0).setCellValue("备注");
        second.createRow(1).createCell(0).setCellValue("不承诺免费维修");
        workbook.write(out);
        var chunks =
            DocumentParser.parse(
                workbook instanceof HSSFWorkbook ? "资料.xls" : "资料.xlsx",
                out.toByteArray(),
                1200,
                120);
        assertEquals(2, chunks.size());
        assertTrue(chunks.getFirst().text().contains("工时: 12.5"));
        assertTrue(chunks.getFirst().text().contains("缓存公式: 5"));
        assertEquals("售后资料", chunks.getFirst().location().path("sheet").asText());
        assertEquals(2, chunks.getFirst().location().path("row").asInt());
      }
    }
  }

  @Test
  void wordAndLongRowsRetainReadableEvidenceAndRejectEmptyAndOversizedInput() throws Exception {
    try (var doc = new XWPFDocument();
        var out = new ByteArrayOutputStream()) {
      doc.createParagraph().createRun().setText("售后资料：费用需要服务站核实。");
      doc.write(out);
      assertTrue(
          DocumentParser.parse("资料.docx", out.toByteArray(), 1200, 120)
              .getFirst()
              .text()
              .contains("服务站核实"));
    }
    try (var pdf = new org.apache.pdfbox.pdmodel.PDDocument();
        var out = new ByteArrayOutputStream()) {
      var page = new org.apache.pdfbox.pdmodel.PDPage();
      pdf.addPage(page);
      try (var stream = new org.apache.pdfbox.pdmodel.PDPageContentStream(pdf, page)) {
        stream.beginText();
        stream.setFont(
            new org.apache.pdfbox.pdmodel.font.PDType1Font(
                org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA),
            12);
        stream.newLineAtOffset(30, 700);
        stream.showText("Source manual");
        stream.endText();
      }
      pdf.save(out);
      var parsed = DocumentParser.parse("manual.pdf", out.toByteArray(), 1200, 120);
      assertTrue(parsed.getFirst().text().contains("Source manual"));
      assertEquals(1, parsed.getFirst().location().path("page").asInt());
    }
    var chunks =
        DocumentParser.parse(
            "长记录.csv",
            ("型号,说明\nX200," + "安全检查".repeat(300)).getBytes(StandardCharsets.UTF_8),
            300,
            30);
    assertTrue(chunks.size() > 1);
    assertTrue(chunks.stream().allMatch(c -> c.text().startsWith("字段: 型号 | 说明\n")));
    assertThrows(Failure.class, () -> DocumentParser.parse("空.txt", new byte[] {32}, 1200, 120));
    assertThrows(
        Failure.class,
        () ->
            DocumentParser.parse(
                "超限.txt", "长".repeat(2_000_001).getBytes(StandardCharsets.UTF_8), 1200, 120));
  }

  @Test
  void scopeRequiresEveryTrustedAttributeAndCannotBeWidenedByPartialMatch() {
    var scope = Json.obj("site_id", "A", "customer_id", "C1");
    assertTrue(KnowledgeService.scopeMatches(scope, Json.obj("site_id", "A", "customer_id", "C1")));
    assertFalse(
        KnowledgeService.scopeMatches(scope, Json.obj("site_id", "B", "customer_id", "C1")));
    assertFalse(KnowledgeService.scopeMatches(scope, Json.obj("site_id", "A")));
    assertThrows(
        Failure.class,
        () -> KnowledgeService.validateScope(Json.obj("site_id", Json.arr().add("A"))));
  }
}
