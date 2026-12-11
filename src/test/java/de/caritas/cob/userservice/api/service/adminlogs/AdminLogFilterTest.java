package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AdminLogFilterTest {

  private static final Set<String> TYPES = Set.of("ADDED", "REMOVED");

  @Test
  void none_Should_FilterNothing() {
    AdminLogFilter filter = AdminLogFilter.none();

    assertThat(filter.from()).isNull();
    assertThat(filter.toExclusive()).isNull();
    assertThat(filter.tenantId()).isNull();
    assertThat(filter.agencyId()).isNull();
    assertThat(filter.types()).isEmpty();
  }

  @Test
  void of_Should_ReadPlainDatesAsWholeBerlinDaysInStoredUtc() {
    // Winter: Berlin is UTC+1, so 1 Dec 00:00 Berlin is 30 Nov 23:00 UTC.
    AdminLogFilter filter = AdminLogFilter.of("2026-12-01", "2026-12-02", null, null, null, TYPES);

    assertThat(filter.from()).isEqualTo(LocalDateTime.of(2026, 11, 30, 23, 0));
    // "to" is inclusive: the whole of 2 Dec Berlin, i.e. up to (excluding) 3 Dec 00:00 Berlin.
    assertThat(filter.toExclusive()).isEqualTo(LocalDateTime.of(2026, 12, 2, 23, 0));
  }

  @Test
  void of_Should_UseSummerOffset_When_DateIsInSummerTime() {
    AdminLogFilter filter = AdminLogFilter.of("2026-07-01", "2026-07-01", null, null, null, TYPES);

    assertThat(filter.from()).isEqualTo(LocalDateTime.of(2026, 6, 30, 22, 0));
    assertThat(filter.toExclusive()).isEqualTo(LocalDateTime.of(2026, 7, 1, 22, 0));
  }

  @Test
  void of_Should_ReadInstantsExactly_AndKeepTheToSecondInclusive() {
    AdminLogFilter filter =
        AdminLogFilter.of(
            "2026-12-01T07:15:00Z", "2026-12-01T09:00:00.500+01:00", null, null, null, TYPES);

    assertThat(filter.from()).isEqualTo(LocalDateTime.of(2026, 12, 1, 7, 15));
    // 09:00:00.5+01:00 is 08:00:00.5 UTC; the whole second 08:00:00 stays in.
    assertThat(filter.toExclusive()).isEqualTo(LocalDateTime.of(2026, 12, 1, 8, 0, 1));
  }

  @Test
  void of_Should_KeepAFractionalFromInstantExact() {
    // The columns hold microseconds (DATETIME(6)); rounding up would drop rows of that second.
    AdminLogFilter filter =
        AdminLogFilter.of("2026-12-01T08:15:00.200Z", null, null, null, null, TYPES);

    assertThat(filter.from()).isEqualTo(LocalDateTime.of(2026, 12, 1, 8, 15, 0, 200_000_000));
  }

  @Test
  void of_Should_AcceptASubSecondWindow() {
    AdminLogFilter filter =
        AdminLogFilter.of(
            "2026-12-01T08:15:00.200Z", "2026-12-01T08:15:00.500Z", null, null, null, TYPES);

    assertThat(filter.from()).isBefore(filter.toExclusive());
  }

  @Test
  void of_Should_AcceptTheSameInstantAsFromAndTo() {
    AdminLogFilter filter =
        AdminLogFilter.of(
            "2026-12-01T08:15:00.200Z", "2026-12-01T08:15:00.200Z", null, null, null, TYPES);

    assertThat(filter.from()).isBefore(filter.toExclusive());
  }

  @Test
  void of_Should_Refuse_When_FromInstantIsAfterToInstantWithinOneSecond() {
    assertThatThrownBy(
            () ->
                AdminLogFilter.of(
                    "2026-12-01T08:15:00.500Z",
                    "2026-12-01T08:15:00.200Z",
                    null,
                    null,
                    null,
                    TYPES))
        .isInstanceOf(BadRequestException.class);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {
        "+999999999-12-31",
        "-999999999-01-01",
        "1969-12-31",
        "+10000-01-01",
        "+999999999-12-31T23:59:59Z",
        "1969-12-31T23:59:59Z",
        "2026-02-30"
      })
  void of_Should_RefuseOutOfRangeDates_AsBadRequest(String value) {
    assertThatThrownBy(() -> AdminLogFilter.of(value, null, null, null, null, TYPES))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> AdminLogFilter.of(null, value, null, null, null, TYPES))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void of_Should_Refuse_When_TheUpperBoundWouldFallInYear10000() {
    assertThatThrownBy(
            () -> AdminLogFilter.of(null, "9999-12-31T23:59:59Z", null, null, null, TYPES))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void of_Should_AcceptTheEdgesOfTheAllowedYears() {
    AdminLogFilter filter = AdminLogFilter.of("1970-01-01", "9999-12-31", null, null, null, TYPES);

    assertThat(filter.from()).isNotNull();
    assertThat(filter.toExclusive()).isNotNull();
  }

  @Test
  void of_Should_TreatBlankDatesAsAbsent() {
    AdminLogFilter filter = AdminLogFilter.of(" ", "", null, null, null, TYPES);

    assertThat(filter.from()).isNull();
    assertThat(filter.toExclusive()).isNull();
  }

  @Test
  void of_Should_Refuse_When_DateIsUnreadable() {
    assertThatThrownBy(() -> AdminLogFilter.of("01.12.2026", null, null, null, null, TYPES))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void of_Should_Refuse_When_FromIsAfterTo() {
    assertThatThrownBy(() -> AdminLogFilter.of("2026-12-03", "2026-12-02", null, null, null, TYPES))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void of_Should_AcceptTheSameDayAsFromAndTo() {
    AdminLogFilter filter = AdminLogFilter.of("2026-12-02", "2026-12-02", null, null, null, TYPES);

    assertThat(filter.from()).isBefore(filter.toExclusive());
  }

  @Test
  void of_Should_NormaliseTypes_AndAcceptCommaSeparatedValues() {
    AdminLogFilter filter =
        AdminLogFilter.of(null, null, null, null, List.of(" added", "removed,ADDED"), TYPES);

    assertThat(filter.types()).containsExactlyInAnyOrder("ADDED", "REMOVED");
  }

  @Test
  void of_Should_Refuse_When_TypeIsUnknown() {
    assertThatThrownBy(
            () -> AdminLogFilter.of(null, null, null, null, List.of("ADDED", "DELETED"), TYPES))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void of_Should_KeepTenantAndAgency() {
    AdminLogFilter filter = AdminLogFilter.of(null, null, 4L, 7L, null, TYPES);

    assertThat(filter.tenantId()).isEqualTo(4L);
    assertThat(filter.agencyId()).isEqualTo(7L);
  }
}
