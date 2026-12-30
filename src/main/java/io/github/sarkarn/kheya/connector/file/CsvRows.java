package io.github.sarkarn.kheya.connector.file;

import io.github.sarkarn.kheya.core.error.NonRetryableException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads a CSV file as it goes; the whole file is never in memory. */
final class CsvRows implements RowSource {

    private final CSVParser parser;
    private final Iterator<CSVRecord> records;
    private final List<String> columns;

    CsvRows(Path file, FileSourceOptions options) throws IOException {
        Reader reader = Files.newBufferedReader(file, Charset.forName(options.encoding()));
        CSVFormat.Builder format = CSVFormat.DEFAULT.builder()
                .setDelimiter(options.delimiter().charAt(0))
                .setIgnoreEmptyLines(true)
                .setTrim(false);
        if (options.header()) {
            format.setHeader().setSkipHeaderRecord(true).setDuplicateHeaderMode(org.apache.commons.csv.DuplicateHeaderMode.DISALLOW);
        }
        try {
            this.parser = CSVParser.builder().setReader(reader).setFormat(format.get()).get();
        } catch (IllegalArgumentException ex) {
            reader.close();
            throw new NonRetryableException("File " + file.getFileName() + ": " + ex.getMessage(), ex);
        }
        this.columns = options.header() ? parser.getHeaderNames().stream().map(CsvRows::stripBom).toList() : null;
        this.records = parser.iterator();
    }

    @Override
    public Map<String, Object> next() {
        if (!records.hasNext()) {
            return null;
        }
        CSVRecord record = records.next();
        Map<String, Object> row = new LinkedHashMap<>();
        if (columns != null) {
            for (int i = 0; i < columns.size(); i++) {
                row.put(columns.get(i), i < record.size() ? record.get(i) : null);
            }
        } else {
            for (int i = 0; i < record.size(); i++) {
                row.put("col" + (i + 1), record.get(i));
            }
        }
        return row;
    }

    private static String stripBom(String name) {
        return name.startsWith("\uFEFF") ? name.substring(1) : name;
    }

    @Override
    public void close() throws IOException {
        parser.close();
    }
}
