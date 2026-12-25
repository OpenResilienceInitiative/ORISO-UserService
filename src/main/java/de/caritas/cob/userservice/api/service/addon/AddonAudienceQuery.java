package de.caritas.cob.userservice.api.service.addon;

import java.time.Instant;
import java.util.List;

/**
 * What an add-on asks for; every given criterion must hold. From is inclusive, until exclusive. The
 * agency, enquiry, acceptance and registration data of an advice seeker must hold for one and the
 * same session.
 *
 * @param role {@code asker} or {@code consultant}
 * @param accepted whether a counsellor accepted the enquiry; null for both
 * @param enquiry whether an advice seeker ever sent a first enquiry; null for both
 * @param registration what the advice seeker's registration says; null for any
 * @param email whether an advice seeker gave an e-mail address; null for both
 * @param usage how the platform is used, per person and not per session; null for any
 * @param agency what the agencies are like: of a counsellor, or of an advice seeker's session
 * @param after last user id of the page before
 * @param limit users per page; 0 for the number only
 */
public record AddonAudienceQuery(
    Long tenantId,
    String role,
    List<Long> agencyIds,
    Instant registeredFrom,
    Instant registeredUntil,
    Instant lastUsedFrom,
    Instant lastUsedUntil,
    Instant enquiryFrom,
    Instant enquiryUntil,
    Boolean accepted,
    Boolean enquiry,
    Registration registration,
    Boolean email,
    Usage usage,
    AgencyFilter agency,
    String after,
    Integer limit) {

  /**
   * Values of one list are alternatives, compared without case; the ages are both inclusive.
   *
   * @param topics names of main topics
   * @param postcodes the first one to five digits
   */
  public record Registration(
      Integer ageFrom,
      Integer ageTo,
      List<String> genders,
      List<String> relations,
      List<String> topics,
      List<String> postcodes) {

    boolean isEmpty() {
      return ageFrom == null
          && ageTo == null
          && isEmpty(genders)
          && isEmpty(relations)
          && isEmpty(topics)
          && isEmpty(postcodes);
    }

    static boolean isEmpty(List<String> values) {
      return values == null || values.isEmpty();
    }
  }

  /** A number with its bounds, both inclusive and both optional. */
  public record Range(Integer min, Integer max) {

    boolean isEmpty() {
      return min == null && max == null;
    }
  }

  /**
   * @param appointments booked one-to-one appointments, also past ones
   * @param activeCases counsellors only: accepted conversations that are not closed
   * @param closedCases counsellors only: closed or archived conversations
   * @param groupChat whether the person is in a group chat now; ended ones leave no trace
   */
  public record Usage(Range appointments, Range activeCases, Range closedCases, Boolean groupChat) {

    boolean isEmpty() {
      return appointments.isEmpty() && !hasCases() && groupChat == null;
    }

    boolean hasCases() {
      return !activeCases.isEmpty() || !closedCases.isEmpty();
    }
  }

  /**
   * One agency must fit all of them; values of one list are alternatives.
   *
   * @param topics names of topics the agency offers
   * @param relations whom the agency counsels, e.g. {@code SELF_COUNSELLING}
   * @param postcodes the first one to five digits of the agency's own postcode
   */
  public record AgencyFilter(List<String> topics, List<String> relations, List<String> postcodes) {

    boolean isEmpty() {
      return Registration.isEmpty(topics)
          && Registration.isEmpty(relations)
          && Registration.isEmpty(postcodes);
    }
  }
}
