package io.github.sarkarn.kheya.connector.file;

import io.github.sarkarn.kheya.core.error.NonRetryableException;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads one sheet of an Excel file (.xlsx or .xls). The workbook is loaded into memory, so files
 * over {@code maxFileSizeMb} are refused. The first non-empty row names the columns; empty rows are skipped.
 */
final class ExcelRows implements RowSource {

    private final Workbook workbook;
    private final Iterator<Row> rows;
    private final List<String> columns = new ArrayList<>();

    ExcelRows(Path file, FileSourceOptions options) throws IOException {
        long size = Files.size(file);
        if (size > options.maxFileSizeMb() * 1024L * 1024L) {
            throw new NonRetryableException("File " + file.getFileName() + " is larger than maxFileSizeMb="
                    + options.maxFileSizeMb());
        }
        try {
            this.workbook = WorkbookFactory.create(file.toFile(), null, true);
        } catch (IOException | RuntimeException ex) {
            throw new NonRetryableException("File " + file.getFileName() + " is not a readable Excel file: "
                    + ex.getClass().getSimpleName(), ex);
        }
        Sheet sheet = options.sheet() == null ? workbook.getSheetAt(0) : workbook.getSheet(options.sheet());
        if (sheet == null) {
            workbook.close();
            throw new NonRetryableException("File " + file.getFileName() + " has no sheet '" + options.sheet() + "'");
        }
        this.rows = sheet.iterator();
        while (rows.hasNext()) {
            Row first = rows.next();
            if (isEmpty(first)) {
                continue;
            }
            for (int i = 0; i < first.getLastCellNum(); i++) {
                Object name = value(first.getCell(i));
                columns.add(name == null || String.valueOf(name).isBlank() ? "col" + (i + 1) : String.valueOf(name).strip());
            }
            break;
        }
    }

    @Override
    public Map<String, Object> next() {
        while (rows.hasNext()) {
            Row row = rows.next();
            if (isEmpty(row)) {
                continue;
            }
            Map<String, Object> record = new LinkedHashMap<>();
            for (int i = 0; i < columns.size(); i++) {
                record.put(columns.get(i), value(row.getCell(i)));
            }
            return record;
        }
        return null;
    }

    private static boolean isEmpty(Row row) {
        for (Cell cell : row) {
            if (value(cell) != null && !String.valueOf(value(cell)).isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static Object value(Cell cell) {
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        return switch (type) {
            case STRING -> cell.getStringCellValue();
            case BOOLEAN -> cell.getBooleanCellValue();
            case NUMERIC -> {
                if (DateUtil.isCellDateFormatted(cell)) {
                    yield cell.getLocalDateTimeCellValue().toString();
                }
                BigDecimal number = BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros();
                yield number.scale() <= 0 && number.abs().compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) < 0
                        ? (Object) number.longValue() : number;
            }
            default -> null;
        };
    }

    @Override
    public void close() throws IOException {
        workbook.close();
    }
}
