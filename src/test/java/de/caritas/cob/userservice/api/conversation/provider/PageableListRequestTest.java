package de.caritas.cob.userservice.api.conversation.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.caritas.cob.userservice.api.conversation.model.PageableListRequest;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PageableListRequestTest {
  @ParameterizedTest
  @CsvSource({"0,0", "0,-1", "0,-999", "-1,10", ",1", "0,"})
  void invalidRangesAreClientErrors(Integer offset, Integer count) {
    var request = PageableListRequest.builder().offset(offset).count(count).build();
    assertThatThrownBy(request::pageable).isInstanceOf(BadRequestException.class);
  }

  @Test
  void databaseWindowPreservesTheExactOffset() {
    var page = PageableListRequest.builder().offset(5).count(10).build().pageable();
    assertThat(page.getOffset()).isEqualTo(5L);
    assertThat(page.getPageSize()).isEqualTo(10);
    assertThat(page.hasPrevious()).isTrue();
    assertThat(page.next().getOffset()).isEqualTo(15L);
    assertThat(page.next().previousOrFirst()).isEqualTo(page);
    assertThat(page.previousOrFirst()).isEqualTo(page.first());
    assertThat(page.withPage(2).getOffset()).isEqualTo(20);
    assertThat(page.withPage(Integer.MAX_VALUE).getOffset()).isEqualTo(10L * Integer.MAX_VALUE);
    assertThatThrownBy(() -> page.withPage(-1)).isInstanceOf(IllegalArgumentException.class);
  }
}
