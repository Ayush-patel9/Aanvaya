package dev.releaselens;

import java.util.List;
import org.springframework.http.ResponseEntity;

/** Builds a backward-compatible array response from at most one lookahead row. */
public final class PageResponse {
    private PageResponse() {}

    public static <T> ResponseEntity<List<T>> of(List<T> rows, int limit) {
        boolean hasMore = rows.size() > limit;
        return ResponseEntity.ok().header("X-Has-More", Boolean.toString(hasMore))
                .body(hasMore ? rows.subList(0, limit) : rows);
    }
}
