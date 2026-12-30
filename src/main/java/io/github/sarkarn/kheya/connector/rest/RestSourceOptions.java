package io.github.sarkarn.kheya.connector.rest;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * A job's {@code source} options for a {@code rest_api} connection.
 *
 * <pre>
 * path: /customers
 * method: GET                      # GET (default) or POST
 * params: {sort: updated_at, updated_since: "{{watermark}}"}   # query parameters
 * headers: {...}                   # added to the connection's headers
 * body: {...}                      # POST only, sent as JSON
 * recordsPath: data                # where the list of records is in the response; omit if the body is the list
 * pagination:
 *   type: page_number              # none (default) | page_number | next_link
 *   pageParam: page                # page_number: query parameter for the page number
 *   sizeParam: page_size           # optional: query parameter for the page size (pageSize)
 *   startPage: 1                   # page_number: first page number
 *   totalPagesPath: total_pages    # page_number: optional; else stops at an empty (or short, with sizeParam) page
 *   nextLinkPath: links.next       # next_link: where the next page's URL is in the response
 * </pre>
 *
 * <p>For an incremental job, {@code {{watermark}}} in params, headers and body is replaced by the
 * run's watermark.
 */
record RestSourceOptions(String path, String method, Map<String, Object> params, Map<String, String> headers,
                         Map<String, Object> body, String recordsPath, Pagination pagination) {

    RestSourceOptions {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        if (path.contains(WATERMARK)) {
            throw new IllegalArgumentException("path cannot contain " + WATERMARK + "; put it in params");
        }
        method = method == null ? "GET" : method.toUpperCase();
        if (!Set.of("GET", "POST").contains(method)) {
            throw new IllegalArgumentException("method must be GET or POST");
        }
        if (body != null && !method.equals("POST")) {
            throw new IllegalArgumentException("body is only allowed with method POST");
        }
        params = params == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(params));
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        pagination = pagination == null ? new Pagination(null, null, null, null, null, null) : pagination;
    }

    static final String WATERMARK = "{{watermark}}";

    /** Whether {@code {{watermark}}} appears in params, headers or body. */
    boolean usesWatermark() {
        String marker = "\u0000watermark\u0000";
        return !withWatermark(marker).equals(this);
    }

    /** These options with {@code {{watermark}}} replaced by {@code value} in params, headers and body. */
    @SuppressWarnings("unchecked")
    RestSourceOptions withWatermark(String value) {
        Map<String, String> renderedHeaders = new LinkedHashMap<>();
        headers.forEach((k, v) -> renderedHeaders.put(k, v.replace(WATERMARK, value)));
        return new RestSourceOptions(path, method, (Map<String, Object>) render(params, value), renderedHeaders,
                (Map<String, Object>) render(body, value), recordsPath, pagination);
    }

    private static Object render(Object node, String value) {
        return switch (node) {
            case null -> null;
            case String text -> text.replace(WATERMARK, value);
            case Map<?, ?> map -> {
                Map<Object, Object> copy = new LinkedHashMap<>();
                map.forEach((k, v) -> copy.put(k, render(v, value)));
                yield copy;
            }
            case java.util.List<?> list -> list.stream().map(item -> render(item, value)).toList();
            default -> node;
        };
    }

    record Pagination(String type, String pageParam, String sizeParam, Integer startPage, String totalPagesPath,
                      String nextLinkPath) {

        Pagination {
            type = type == null ? "none" : type;
            switch (type) {
                case "none" -> {
                }
                case "page_number" -> {
                    pageParam = pageParam == null ? "page" : pageParam;
                    startPage = startPage == null ? 1 : startPage;
                }
                case "next_link" -> {
                    if (nextLinkPath == null || nextLinkPath.isBlank()) {
                        throw new IllegalArgumentException("pagination.nextLinkPath is required for next_link paging");
                    }
                }
                default -> throw new IllegalArgumentException(
                        "pagination.type must be none, page_number or next_link; was '" + type + "'");
            }
        }
    }
}
