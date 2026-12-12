package com.allocata.core.api;

import java.util.List;
import java.util.function.Function;

import org.springframework.data.domain.Page;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * One page of a list, with the numbers a client needs to ask for the next one. Spring's own
 * {@link Page} is not returned directly, so the JSON shape stays ours.
 */
public record PageResponse<T>(
		List<T> items,
		int page,
		int size,
		@JsonProperty("total_items") long totalItems,
		@JsonProperty("total_pages") int totalPages) {

	/** Turns a page of database rows into a page of responses. */
	public static <E, T> PageResponse<T> from(Page<E> found, Function<E, T> toResponse) {
		return new PageResponse<>(found.getContent().stream().map(toResponse).toList(), found.getNumber(),
				found.getSize(), found.getTotalElements(), found.getTotalPages());
	}
}
