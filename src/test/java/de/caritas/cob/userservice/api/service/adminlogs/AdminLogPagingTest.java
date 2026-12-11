package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import org.junit.jupiter.api.Test;

class AdminLogPagingTest {

  @Test
  void of_Should_ClampPageAndPerPage() {
    AdminLogPaging paging = AdminLogPaging.of(-3, 9999);

    assertThat(paging.page()).isEqualTo(1);
    assertThat(paging.perPage()).isEqualTo(200);
    assertThat(paging.offset()).isZero();
  }

  @Test
  void of_Should_ComputeTheOffset() {
    assertThat(AdminLogPaging.of(3, 20).offset()).isEqualTo(40L);
  }

  @Test
  void of_Should_Refuse_When_TheOffsetWouldOverflow() {
    // page=2147483647&perPage=200 overflowed an int offset and answered 500.
    assertThatThrownBy(() -> AdminLogPaging.of(Integer.MAX_VALUE, 200))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void of_Should_Refuse_When_TheOffsetIsBeyondTheBound() {
    assertThatThrownBy(() -> AdminLogPaging.of((int) (AdminLogPaging.MAX_OFFSET / 20 + 2), 20))
        .isInstanceOf(BadRequestException.class);
    assertThat(AdminLogPaging.of((int) (AdminLogPaging.MAX_OFFSET / 20 + 1), 20).offset())
        .isEqualTo(AdminLogPaging.MAX_OFFSET);
  }
}
