package io.github.sarkarn.kheya.connector.file;

import io.github.sarkarn.kheya.connector.Page;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.connector.Watermark;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.util.MapPaths;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the matching files one after another, a page at a time. The cursor is
 * {@code {file: name, row: rows read in it}}, so a resumed run carries on in the right file.
 * With a watermark, only records whose field is greater are returned (others are read and dropped).
 */
final class FileReader implements SourceReader {

    private final List<Path> files;
    private final FileSourceOptions options;
    private final Watermark watermark;

    private int fileIndex = -1;
    private long row;
    private RowSource open;

    FileReader(List<Path> files, FileSourceOptions options, Watermark watermark) {
        this.files = files;
        this.options = options;
        this.watermark = watermark;
    }

    @Override
    public Page read(Object cursor, int pageSize) throws Exception {
        if (files.isEmpty()) {
            return new Page(List.of(), null);
        }
        position(cursor);
        List<Map<String, Object>> records = new ArrayList<>(pageSize);
        while (records.size() < pageSize) {
            Map<String, Object> record = open.next();
            if (record == null) {
                if (!nextFile()) {
                    return new Page(records, null, 1.0, files.size() + " of " + files.size() + " file(s) read");
                }
                continue;
            }
            row++;
            if (options.fileInfo()) {
                record.put("_file", files.get(fileIndex).getFileName().toString());
                record.put("_row", row);
            }
            if (newerThanWatermark(record)) {
                records.add(record);
            }
        }
        Map<String, Object> next = new LinkedHashMap<>();
        next.put("file", files.get(fileIndex).getFileName().toString());
        next.put("row", row);
        return new Page(records, next, (double) fileIndex / files.size(),
                "reading file " + (fileIndex + 1) + " of " + files.size());
    }

    /** Opens the file and skips the rows the cursor says were read, unless already there. */
    private void position(Object cursor) throws Exception {
        if (cursor == null) {
            if (open == null) {
                openFile(0);
            }
            return;
        }
        if (!(cursor instanceof Map<?, ?> map) || !(map.get("file") instanceof String name)
                || !(map.get("row") instanceof Number rowsRead)) {
            throw new NonRetryableException("A file source cannot use this cursor");
        }
        int index = -1;
        for (int i = 0; i < files.size(); i++) {
            if (files.get(i).getFileName().toString().equals(name)) {
                index = i;
            }
        }
        if (index < 0) {
            throw new NonRetryableException("File " + name + " is no longer there; it cannot be resumed");
        }
        if (index == fileIndex && row == rowsRead.longValue()) {
            return;
        }
        openFile(index);
        while (row < rowsRead.longValue() && open.next() != null) {
            row++;
        }
    }

    private void openFile(int index) throws Exception {
        closeOpen();
        fileIndex = index;
        row = 0;
        Path file = files.get(index);
        open = options.excel() ? new ExcelRows(file, options) : new CsvRows(file, options);
    }

    private boolean nextFile() throws Exception {
        if (fileIndex + 1 >= files.size()) {
            closeOpen();
            return false;
        }
        openFile(fileIndex + 1);
        return true;
    }

    private boolean newerThanWatermark(Map<String, Object> record) {
        if (watermark == null || watermark.value() == null) {
            return true;
        }
        String value = watermark.type().text(MapPaths.get(record, watermark.field()));
        return value != null && watermark.type().compare(value, watermark.value()) > 0;
    }

    private void closeOpen() throws Exception {
        if (open != null) {
            open.close();
            open = null;
        }
    }

    @Override
    public void close() throws Exception {
        closeOpen();
    }
}
