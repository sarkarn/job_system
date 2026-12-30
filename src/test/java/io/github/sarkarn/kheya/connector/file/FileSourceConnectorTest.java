package io.github.sarkarn.kheya.connector.file;

import io.github.sarkarn.kheya.connector.Page;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.connector.Watermark;
import io.github.sarkarn.kheya.connector.WatermarkType;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileSourceConnectorTest {

    @TempDir
    Path dir;

    private final FileSourceConnector connector = new FileSourceConnector();

    private SourceReader open(Map<String, Object> options, Watermark watermark) {
        return connector.open("drops", Map.of("directory", dir.toString()), connector.parseOptions(options), watermark);
    }

    private static List<Map<String, Object>> readAll(SourceReader reader, int pageSize, List<Object> cursors) throws Exception {
        List<Map<String, Object>> all = new ArrayList<>();
        Object cursor = null;
        do {
            Page page = reader.read(cursor, pageSize);
            all.addAll(page.records());
            cursor = page.nextCursor();
            cursors.add(cursor);
        } while (cursor != null);
        return all;
    }

    @Test
    void csvFiles_matchingTheGlob_areReadInNameOrder_aPageAtATime() throws Exception {
        Files.writeString(dir.resolve("customers_2.csv"), "id,name\n3,Cy\n");
        Files.writeString(dir.resolve("customers_1.csv"), "\uFEFFid,name\n1,Ann\n\n2,\"Bob, Jr\"\n");
        Files.writeString(dir.resolve("other.csv"), "id,name\n9,No\n");

        List<Object> cursors = new ArrayList<>();
        try (SourceReader reader = open(Map.of("path", "customers_*.csv", "fileInfo", true), null)) {
            List<Map<String, Object>> rows = readAll(reader, 2, cursors);

            assertThat(rows).extracting(row -> row.get("name")).containsExactly("Ann", "Bob, Jr", "Cy");
            assertThat(rows.getFirst()).containsEntry("id", "1").containsEntry("_file", "customers_1.csv").containsEntry("_row", 1L);
        }
        assertThat(cursors.getFirst()).isEqualTo(Map.of("file", "customers_1.csv", "row", 2L));
        assertThat(cursors.getLast()).isNull();
    }

    @Test
    void aCursorFromACheckpoint_carriesOnInTheRightFile() throws Exception {
        Files.writeString(dir.resolve("a.csv"), "id\n1\n2\n3\n");
        Files.writeString(dir.resolve("b.csv"), "id\n4\n");
        try (SourceReader reader = open(Map.of("path", "*.csv"), null)) {
            Page page = reader.read(Map.of("file", "a.csv", "row", 2), 10);   // as JSON gives it back

            assertThat(page.records()).extracting(row -> row.get("id")).containsExactly("3", "4");
            assertThat(page.nextCursor()).isNull();
        }
        try (SourceReader reader = open(Map.of("path", "*.csv"), null)) {
            assertThatThrownBy(() -> reader.read(Map.of("file", "gone.csv", "row", 1), 10))
                    .isInstanceOf(NonRetryableException.class).hasMessageContaining("gone.csv is no longer there");
        }
    }

    @Test
    void withoutAHeader_columnsAreNumbered_andOtherDelimitersWork() throws Exception {
        Files.writeString(dir.resolve("x.txt"), "1;Ann\n2;Bob\n");
        try (SourceReader reader = open(Map.of("path", "x.txt", "header", false, "delimiter", ";"), null)) {
            assertThat(reader.read(null, 10).records()).first().isEqualTo(Map.of("col1", "1", "col2", "Ann"));
        }
    }

    @Test
    void aWatermark_keepsOnlyNewerRecords() throws Exception {
        Files.writeString(dir.resolve("c.csv"), "id,updated_at\n1,2026-01-01T00:00:00Z\n2,2026-03-01T00:00:00Z\n3,\n");
        Watermark since = new Watermark("updated_at", WatermarkType.of("timestamp"), "2026-02-01T00:00:00Z");
        try (SourceReader reader = open(Map.of("path", "c.csv"), since)) {
            assertThat(reader.read(null, 10).records()).extracting(row -> row.get("id")).containsExactly("2");
        }
    }

    @Test
    void noMatchingFile_meansNoRecords() throws Exception {
        try (SourceReader reader = open(Map.of("path", "*.csv"), null)) {
            Page page = reader.read(null, 10);
            assertThat(page.records()).isEmpty();
            assertThat(page.nextCursor()).isNull();
        }
    }

    @Test
    void excel_readsTheSheet_withNumbersDatesAndFormulas() throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); OutputStream out = Files.newOutputStream(dir.resolve("prices.xlsx"))) {
            workbook.createSheet("Notes");
            Sheet sheet = workbook.createSheet("Prices");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("sku");
            header.createCell(1).setCellValue("qty");
            header.createCell(2).setCellValue("price");
            header.createCell(3).setCellValue("since");
            header.createCell(4).setCellValue("total");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("A-1");
            row.createCell(1).setCellValue(3);
            row.createCell(2).setCellValue(2.5);
            CellStyle date = workbook.createCellStyle();
            date.setDataFormat(workbook.getCreationHelper().createDataFormat().getFormat("yyyy-mm-dd"));
            row.createCell(3).setCellValue(LocalDateTime.of(2026, 3, 1, 0, 0));
            row.getCell(3).setCellStyle(date);
            row.createCell(4).setCellFormula("B2*C2");
            workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
            sheet.createRow(3); // an empty row is skipped
            workbook.write(out);
        }
        try (SourceReader reader = open(Map.of("path", "prices.xlsx", "sheet", "Prices"), null)) {
            Page page = reader.read(null, 10);
            assertThat(page.records()).singleElement().satisfies(record -> assertThat(record)
                    .containsEntry("sku", "A-1").containsEntry("qty", 3L)
                    .containsEntry("price", new java.math.BigDecimal("2.5"))
                    .containsEntry("since", "2026-03-01T00:00").containsEntry("total", new java.math.BigDecimal("7.5")));
            assertThat(page.nextCursor()).isNull();
        }
        try (SourceReader reader = open(Map.of("path", "prices.xlsx", "sheet", "Nope"), null)) {
            assertThatThrownBy(() -> reader.read(null, 10)).hasMessageContaining("has no sheet 'Nope'");
        }
    }

    @Test
    void pathsOutsideTheFolder_areRefused() {
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "../etc/passwd")))
                .hasMessageContaining("sub-folders and '..' are not allowed");
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "sub/x.csv")))
                .hasMessageContaining("sub-folders");
        assertThatThrownBy(() -> connector.parseOptions(Map.of("path", "x.csv", "format", "json")))
                .hasMessageContaining("format must be csv or excel");
    }
}
