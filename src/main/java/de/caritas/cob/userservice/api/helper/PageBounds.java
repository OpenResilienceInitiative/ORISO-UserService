package de.caritas.cob.userservice.api.helper;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;

/** Limits at the HTTP boundary. Existing admin clients include large directory exports. */
public final class PageBounds {
  private static final int MAX_CONVERSATIONS = 1_000;
  private static final int MAX_DIRECTORY_ENTRIES = 10_000;

  private PageBounds() {}

  public static void conversations(Integer offset, Integer count) {
    if (offset == null || offset < 0 || count == null || count < 1 || count > MAX_CONVERSATIONS) {
      throw new BadRequestException(
          "Expected a non-negative offset and a count between 1 and " + MAX_CONVERSATIONS);
    }
  }

  /** Some legacy directory endpoints also accept zero as the first page. */
  public static void directory(Integer page, Integer size) {
    if (page == null || page < 0 || size == null || size < 1 || size > MAX_DIRECTORY_ENTRIES) {
      throw new BadRequestException(
          "Expected a valid page and a page size between 1 and " + MAX_DIRECTORY_ENTRIES);
    }
    if ((page - 1L) * size > Integer.MAX_VALUE) {
      throw new BadRequestException("The page offset exceeds the supported range");
    }
  }
}
