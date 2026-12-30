package io.github.sarkarn.kheya.notify;

import io.github.sarkarn.kheya.service.WriteLogService.FailedWrite;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Failed records as CSV, for a notification attachment. Payloads are left out: an email leaves
 * the system, so it carries record keys and errors only; GET /api/v1/runs/{id}/failures shows more.
 */
final class FailedRecordsCsv {

    private static final String[] HEADER = {"page", "stage", "scope", "record_key", "record_count", "error", "time"};

    private FailedRecordsCsv() {
    }

    static byte[] write(List<FailedWrite> failures) {
        StringWriter out = new StringWriter();
        try (CSVPrinter csv = new CSVPrinter(out, CSVFormat.DEFAULT.builder().setHeader(HEADER).get())) {
            for (FailedWrite failure : failures) {
                csv.printRecord(failure.pageNo(), failure.stage(), failure.scope(), cell(failure.recordKey()),
                        failure.recordCount(), cell(failure.errorMessage()), failure.createdAt());
            }
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        // A BOM so that spreadsheet programs read the file as UTF-8.
        return ("\uFEFF" + out).getBytes(StandardCharsets.UTF_8);
    }

    /** Stops a spreadsheet from running a value that comes from source data as a formula. */
    static String cell(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        char first = value.charAt(0);
        return first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r'
                ? "'" + value : value;
    }
}
