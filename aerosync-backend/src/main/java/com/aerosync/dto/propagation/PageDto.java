package com.aerosync.dto.propagation;

import java.util.List;

/** A page of results: {@code page} is 0-based. */
public record PageDto<T>(List<T> items, int page, int size, long total) {
}
