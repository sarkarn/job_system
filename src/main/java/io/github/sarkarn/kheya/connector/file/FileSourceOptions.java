package io.github.sarkarn.kheya.connector.file;

import java.nio.charset.Charset;
import java.util.Locale;
import java.util.Set;

/**
 * A job's {@code source} options for a {@code file} connection.
 *
 * <pre>
 * source:
 *   connectionRef: drops
 *   path: "customers_*.csv"   # a file name or glob in the connection's folder (no sub-folders);
 *                             # matching files are read in name order
 *   format: csv               # csv | excel; by default from the extension (.csv .txt / .xlsx .xls)
 *   delimiter: ","            # csv
 *   header: true              # csv: the first line names the columns; otherwise col1, col2, ...
 *   encoding: UTF-8           # csv
 *   sheet: Customers          # excel: the sheet to read (default: the first); its first row names the columns
 *   maxFileSizeMb: 50         # excel files are read into memory, so larger ones are refused
 *   fileInfo: false           # add _file and _row to each record (handy as a record key)
 * </pre>
 *
 * CSV values are text; Excel numbers come as numbers, dates as ISO local date-times.
 */
record FileSourceOptions(String path, String format, String delimiter, Boolean header, String encoding,
                         String sheet, Integer maxFileSizeMb, Boolean fileInfo) {

    FileSourceOptions {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        if (path.contains("/") || path.contains("\\") || path.contains("..")) {
            throw new IllegalArgumentException("path must be a file name or glob in the connection's folder;"
                    + " sub-folders and '..' are not allowed");
        }
        if (format == null) {
            String lower = path.toLowerCase(Locale.ROOT);
            format = lower.endsWith(".xlsx") || lower.endsWith(".xls") ? "excel" : "csv";
        }
        if (!Set.of("csv", "excel").contains(format)) {
            throw new IllegalArgumentException("format must be csv or excel; was '" + format + "'");
        }
        delimiter = delimiter == null ? "," : delimiter;
        if (delimiter.length() != 1) {
            throw new IllegalArgumentException("delimiter must be one character");
        }
        header = header == null || header;
        encoding = encoding == null ? "UTF-8" : encoding;
        if (!Charset.isSupported(encoding)) {
            throw new IllegalArgumentException("encoding '" + encoding + "' is not supported");
        }
        maxFileSizeMb = maxFileSizeMb == null ? 50 : maxFileSizeMb;
        if (maxFileSizeMb < 1) {
            throw new IllegalArgumentException("maxFileSizeMb must be at least 1");
        }
        fileInfo = fileInfo != null && fileInfo;
    }

    boolean excel() {
        return format.equals("excel");
    }
}
