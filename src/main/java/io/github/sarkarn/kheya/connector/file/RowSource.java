package io.github.sarkarn.kheya.connector.file;

import java.util.Map;

/** The records of one open file, in order. */
interface RowSource extends AutoCloseable {

    /** The next record, or null at the end of the file. */
    Map<String, Object> next() throws Exception;

    @Override
    void close() throws Exception;
}
