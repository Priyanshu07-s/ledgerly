package com.ledgerly.ledger;

import java.util.List;

/**
 * Generic paginated API response envelope with clamped page size metadata.
 */
public record PageResponse<T>(
    List<T> items,
    int page,
    int size,
    long totalElements,
    int totalPages,
    boolean hasNext
) {
    public static <T> PageResponse<T> of(List<T> items, int page, int size, long totalElements) {
        int totalPages = totalElements == 0 ? 0 : (int) ((totalElements + size - 1L) / size);
        boolean hasNext = (long) (page + 1) * size < totalElements;
        return new PageResponse<>(List.copyOf(items), page, size, totalElements, totalPages, hasNext);
    }
}
