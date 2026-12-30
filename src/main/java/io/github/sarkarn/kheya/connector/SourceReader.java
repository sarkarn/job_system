package io.github.sarkarn.kheya.connector;

/** Reads one run's records, page by page. Not shared between threads. */
public interface SourceReader extends AutoCloseable {

    /**
     * Reads one page.
     *
     * @param cursor   {@code null} for the first page, then the previous page's {@code nextCursor}
     * @param pageSize the number of records to ask for
     */
    Page read(Object cursor, int pageSize) throws Exception;

    @Override
    default void close() throws Exception {
    }
}
