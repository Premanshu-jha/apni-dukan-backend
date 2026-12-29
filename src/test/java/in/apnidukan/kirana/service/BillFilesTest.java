package in.apnidukan.kirana.service;

import in.apnidukan.kirana.service.KiranaDocumentAi.BillLine;
import in.apnidukan.kirana.service.KiranaDocumentAi.Page;
import in.apnidukan.kirana.service.KiranaDocumentAi.PurchaseFacts;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Distributors' Excel and Word bills, as real files with numbers, dates and formulas in them (Apache POI). */
class BillFilesTest {

    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String XLS = "application/vnd.ms-excel";
    private static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    private final BillFiles files = new BillFiles();

    @Test
    void anExcelBillWithNumbersADateAndAFormulaIsRead() throws IOException {
        try (Workbook book = new XSSFWorkbook()) {
            check(files.prepare("PURCHASE", List.of(new Page(bill(book), XLSX))));
        }
    }

    @Test
    void anOldExcelBillIsReadTheSame() throws IOException {
        try (Workbook book = new HSSFWorkbook()) {
            check(files.prepare("PURCHASE", List.of(new Page(bill(book), XLS))));
        }
    }

    @Test
    void aWordBillBecomesItsText() throws IOException {
        byte[] docx;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("Sharma Agencies, bill SA/1001");
            doc.createTable(1, 2).getRow(0).getCell(0).setText("Amul Taaza 500 ml");
            doc.write(out);
            docx = out.toByteArray();
        }
        BillFiles.Prepared read = files.prepare("PURCHASE", List.of(new Page(docx, DOCX)));
        assertThat(read.problem()).isNull();
        assertThat(read.pages()).hasSize(1);
        assertThat(read.pages().get(0).contentType()).isEqualTo("text/plain");
        assertThat(new String(read.pages().get(0).bytes(), StandardCharsets.UTF_8))
                .contains("Sharma Agencies, bill SA/1001").contains("Amul Taaza 500 ml");
    }

    @Test
    void aFileThatIsNotExcelIsAProblemInWordsNotAFailure() {
        byte[] broken = "not a workbook".getBytes(StandardCharsets.UTF_8);
        assertThat(files.prepare("PURCHASE", List.of(new Page(broken, XLSX))).problem()).isNotBlank();
    }

    /** A bill as billing software writes it: the amount is a formula, with its value kept in the file. */
    private static byte[] bill(Workbook book) throws IOException {
        Sheet sheet = book.createSheet("Invoice");
        sheet.createRow(0).createCell(0).setCellValue("Sharma Agencies");
        Row number = sheet.createRow(1);
        number.createCell(0).setCellValue("Invoice No:");
        number.createCell(1).setCellValue("SA/1001");
        Row day = sheet.createRow(2);
        day.createCell(0).setCellValue("Date:");
        CellStyle asDate = book.createCellStyle();
        asDate.setDataFormat(book.createDataFormat().getFormat("dd/mm/yyyy"));
        day.createCell(1).setCellValue(LocalDate.of(2026, 11, 15));
        day.getCell(1).setCellStyle(asDate);
        Row head = sheet.createRow(4);
        List<String> names = List.of("Item Description", "Qty", "Rate", "Amount");
        for (int c = 0; c < names.size(); c++) {
            head.createCell(c).setCellValue(names.get(c));
        }
        Row line = sheet.createRow(5);
        line.createCell(0).setCellValue("AMUL TAZA 500ML TM");
        line.createCell(1).setCellValue(24);
        line.createCell(2).setCellValue(26.5);
        line.createCell(3).setCellFormula("B6*C6");
        book.getCreationHelper().createFormulaEvaluator().evaluateAll();
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            book.write(out);
            return out.toByteArray();
        }
    }

    private static void check(BillFiles.Prepared read) {
        assertThat(read.problem()).isNull();
        PurchaseFacts facts = read.facts();
        assertThat(facts).isNotNull();
        assertThat(facts.billNo()).isEqualTo("SA/1001");
        assertThat(facts.billDate()).isEqualTo(LocalDate.of(2026, 11, 15));
        assertThat(facts.lines()).hasSize(1);
        BillLine line = facts.lines().get(0);
        assertThat(line.quantity()).isEqualByComparingTo("24");
        assertThat(line.ratePaise()).isEqualTo(2650L);
        // POI 5 gave the formula itself ("B6*C6") here, so the amount was lost
        assertThat(line.amountPaise()).isEqualTo(63600L);
    }
}
