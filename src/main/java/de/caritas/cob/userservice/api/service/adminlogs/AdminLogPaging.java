package de.caritas.cob.userservice.api.service.adminlogs;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;

/**
 * Page and page size of an admin log, clamped to 1..200 per page. The offset is computed as a
 * {@code long}; one beyond {@link #MAX_OFFSET} rows is refused (400) instead of overflowing.
 */
public record AdminLogPaging(int page, int perPage, long offset) {

  public static final int MAX_PER_PAGE = 200;

  /** No admin reads a log a million rows deep; a filter does that job. */
  public static final long MAX_OFFSET = 1_000_000L;

  public static AdminLogPaging of(int page, int perPage) {
    int safePerPage = Math.min(Math.max(perPage, 1), MAX_PER_PAGE);
    int safePage = Math.max(page, 1);
    long offset = (safePage - 1L) * safePerPage;
    if (offset > MAX_OFFSET) {
      throw new BadRequestException("Log page lies beyond " + MAX_OFFSET + " rows");
    }
    return new AdminLogPaging(safePage, safePerPage, offset);
  }
}
