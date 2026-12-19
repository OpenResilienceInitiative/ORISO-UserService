package de.caritas.cob.userservice.api.conversation.model;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import java.util.List;
import lombok.Builder;
import lombok.Getter;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

@Getter
@Builder
public class PageableListRequest {

  private final Integer offset;
  private final Integer count;

  public <T> List<T> slice(List<T> rows) {
    validate();
    if (offset >= rows.size()) {
      return List.of();
    }
    return rows.subList(offset, offset + Math.min(count, rows.size() - offset));
  }

  public Pageable pageable() {
    validate();
    return new OffsetPage(offset, count);
  }

  private void validate() {
    if (offset == null || offset < 0 || count == null || count < 1) {
      throw new BadRequestException("Expected a non-negative offset and a positive count");
    }
  }

  /** Spring Data binds getOffset() directly. The page number is only informational. */
  private record OffsetPage(long offset, int count) implements Pageable {
    @Override
    public int getPageNumber() {
      return Math.toIntExact(offset / count);
    }

    @Override
    public int getPageSize() {
      return count;
    }

    @Override
    public long getOffset() {
      return offset;
    }

    @Override
    public Sort getSort() {
      return Sort.unsorted();
    }

    @Override
    public Pageable next() {
      return new OffsetPage(offset + count, count);
    }

    @Override
    public Pageable previousOrFirst() {
      return new OffsetPage(Math.max(0, offset - count), count);
    }

    @Override
    public Pageable first() {
      return new OffsetPage(0, count);
    }

    @Override
    public boolean hasPrevious() {
      return offset > 0;
    }

    @Override
    public Pageable withPage(int index) {
      if (index < 0) throw new IllegalArgumentException("Invalid page index");
      return new OffsetPage((long) index * count, count);
    }
  }
}
