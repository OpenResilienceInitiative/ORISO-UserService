package de.caritas.cob.userservice.api.service.addon;

import de.caritas.cob.userservice.api.adapters.web.dto.AddonAudienceDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Range;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Registration;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Finds the users of one tenant an add-on may address on its own schedule, e.g. everybody whose
 * first enquiry was four weeks ago (contract oriso-addon/v1, ADR-034). Called by the AddonService
 * only. Accounts that are deleted, being deleted or temporary (live chat) are never part of it.
 */
@Service
@RequiredArgsConstructor
public class AddonAudienceService {

  static final int DEFAULT_LIMIT = 500;
  static final int MAX_LIMIT = 1000;

  /** Sessions without a tenant belong to tenant 1, as for the rest of the add-on context. */
  private static final Long LEGACY_TENANT = 1L;

  private static final List<SessionStatus> ACTIVE_CASE = List.of(SessionStatus.IN_PROGRESS);

  private static final List<SessionStatus> CLOSED_CASE =
      List.of(SessionStatus.DONE, SessionStatus.IN_ARCHIVE);

  private static final List<SessionStatus> ACCEPTED =
      List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE, SessionStatus.IN_ARCHIVE);

  /**
   * A conversation that counts: not deleted, not an anonymous live chat and not a group chat, whose
   * session belongs to the Träger's technical {@code group-chat-system} user.
   */
  private static final String REAL_SESSION =
      " AND s.registrationType <> :anonymous AND s.deleteDate IS NULL"
          + " AND s.user.userId NOT LIKE 'group-chat-system%'";

  /** What a session without a postcode holds. */
  private static final String DUMMY_POSTCODE = "00000";

  private static final String ASKER_IN_GROUP_CHAT =
      "EXISTS (SELECT m.id FROM UserChat m WHERE m.user = u AND m.chat.appointmentRoom = FALSE)";

  /** Group chats among counsellors only are no counselling; old rows of them have no type. */
  private static final String CONSULTANT_IN_GROUP_CHAT =
      "EXISTS (SELECT c.id FROM Chat c WHERE c.appointmentRoom = FALSE"
          + " AND (c.conversationType <> :internalGroup"
          + " OR (c.conversationType IS NULL AND c.repetitive = TRUE))"
          + " AND (c.chatOwner = u OR EXISTS (SELECT p.id FROM GroupChatParticipant p"
          + " WHERE p.seriesId = c.id AND p.consultantId = u.id)))";

  private static final Pattern POSTCODE = Pattern.compile("\\d{1,5}");

  private final @NonNull AddonAgencyFinder agencyFinder;

  @Value("${identity.email-dummy-suffix:}")
  private String emailDummySuffix;

  @PersistenceContext private EntityManager entityManager;

  @Transactional(readOnly = true)
  public AddonAudienceDTO find(AddonAudienceQuery query) {
    if (query.tenantId() == null || query.tenantId() <= 0) {
      throw new BadRequestException("tenantId must be a positive number");
    }
    int limit = query.limit() == null ? DEFAULT_LIMIT : query.limit();
    if (limit < 0 || limit > MAX_LIMIT) {
      throw new BadRequestException("limit must be between 0 and " + MAX_LIMIT);
    }
    var condition =
        switch (query.role() == null ? "" : query.role()) {
          case AddonContextService.ASKER -> askers(query);
          case AddonContextService.CONSULTANT -> consultants(query);
          default -> throw new BadRequestException("role must be 'asker' or 'consultant'");
        };

    long total =
        bind(condition, "SELECT COUNT(u) " + condition.from(), Long.class).getSingleResult();
    if (limit == 0) {
      return new AddonAudienceDTO(total, List.of(), null);
    }
    var page = "SELECT " + condition.id() + " " + condition.from();
    if (query.after() != null) {
      page += " AND " + condition.id() + " > :after";
      condition.parameters().put("after", query.after());
    }
    var ids =
        bind(condition, page + " ORDER BY " + condition.id(), String.class)
            .setMaxResults(limit + 1)
            .getResultList();
    boolean more = ids.size() > limit;
    var userIds = more ? List.copyOf(ids.subList(0, limit)) : List.copyOf(ids);
    return new AddonAudienceDTO(total, userIds, more ? userIds.get(limit - 1) : null);
  }

  private Condition askers(AddonAudienceQuery query) {
    var parameters = new HashMap<String, Object>();
    var from =
        new StringBuilder(
            "FROM User u WHERE u.deleteDate IS NULL AND u.temporaryAccount = FALSE"
                + " AND u.userId NOT LIKE 'group-chat-system%'");
    account(from, parameters, query, "u.userId");
    if (query.email() != null) {
      email(from, parameters, query.email());
    }
    if (query.usage() != null && query.usage().hasCases()) {
      throw new BadRequestException("activeCases and closedCases apply to consultants only");
    }
    if (query.enquiry() != null) {
      from.append(query.enquiry() ? " AND EXISTS" : " AND NOT EXISTS")
          .append(" (SELECT s.id FROM Session s WHERE s.user = u")
          .append(" AND s.enquiryMessageDate IS NOT NULL")
          .append(REAL_SESSION);
      tenant(from, "s", query);
      from.append(")");
    }
    usage(from, parameters, query, "s.user = u");
    if (concernsSession(query)) {
      from.append(" AND EXISTS (SELECT s.id FROM Session s WHERE s.user = u").append(REAL_SESSION);
      tenant(from, "s", query);
      agencies(
          from,
          parameters,
          query,
          "s",
          "SELECT DISTINCT s.agencyId FROM Session s WHERE s.agencyId IS NOT NULL");
      period(
          from,
          parameters,
          "s.enquiryMessageDate",
          "enquiry",
          query.enquiryFrom(),
          query.enquiryUntil());
      if (query.accepted() != null) {
        from.append(" AND s.status ")
            .append(query.accepted() ? "IN" : "NOT IN")
            .append(" :accepted");
        parameters.put("accepted", ACCEPTED);
      }
      if (query.registration() != null) {
        registration(from, parameters, query.registration(), query.tenantId());
      }
      from.append(")");
    }
    return condition("u.userId", from, parameters);
  }

  private Condition consultants(AddonAudienceQuery query) {
    if (query.enquiryFrom() != null
        || query.enquiryUntil() != null
        || query.accepted() != null
        || query.enquiry() != null
        || query.email() != null
        || hasRegistration(query)) {
      throw new BadRequestException(
          "enquiry, accepted, email and registration data apply to askers only");
    }
    var parameters = new HashMap<String, Object>();
    var from =
        new StringBuilder("FROM Consultant u WHERE u.deleteDate IS NULL AND u.status = :created");
    parameters.put("created", ConsultantStatus.CREATED);
    account(from, parameters, query, "u.id");
    usage(from, parameters, query, "s.consultant = u");
    if (hasAgencies(query)) {
      from.append(" AND EXISTS (SELECT a.id FROM ConsultantAgency a WHERE a.consultant = u")
          .append(" AND a.deleteDate IS NULL");
      agencies(
          from,
          parameters,
          query,
          "a",
          "SELECT DISTINCT a.agencyId FROM ConsultantAgency a WHERE a.deleteDate IS NULL");
      from.append(")");
    }
    return condition("u.id", from, parameters);
  }

  private static Condition condition(
      String id, StringBuilder from, Map<String, Object> parameters) {
    if (from.indexOf(REAL_SESSION) >= 0) {
      parameters.put("anonymous", RegistrationType.ANONYMOUS);
    }
    return new Condition(id, from.toString(), parameters);
  }

  /** Restricts {@code alias} to the wanted agencies: by id, by what they are like, or both. */
  private void agencies(
      StringBuilder from,
      Map<String, Object> parameters,
      AddonAudienceQuery query,
      String alias,
      String allOfTenant) {
    if (!hasAgencies(query)) {
      return;
    }
    var ids = query.agencyIds();
    if (query.agency() != null && !query.agency().isEmpty()) {
      checkPostcodes(query.agency().postcodes());
      if (ids == null || ids.isEmpty()) {
        var candidates = new StringBuilder(allOfTenant);
        tenant(candidates, allOfTenant.contains(" s ") ? "s" : "a.consultant", query);
        ids =
            entityManager
                .createQuery(candidates.toString(), Long.class)
                .setParameter("tenantId", query.tenantId())
                .getResultList();
      }
      ids = agencyFinder.matching(query.tenantId(), ids, query.agency());
    }
    if (ids.isEmpty()) {
      from.append(" AND 1 = 0");
    } else {
      from.append(" AND ").append(alias).append(".agencyId IN :agencyIds");
      parameters.put("agencyIds", ids);
    }
  }

  /** How the person uses the platform; {@code whose} ties a session to them. */
  private static void usage(
      StringBuilder from, Map<String, Object> parameters, AddonAudienceQuery query, String whose) {
    var usage = query.usage();
    if (usage == null || usage.isEmpty()) {
      return;
    }
    var sessions = new StringBuilder(whose).append(REAL_SESSION);
    tenant(sessions, "s", query);
    if (!usage.appointments().isEmpty()) {
      // Those counted for the statistics live on in the summary once they are deleted (ADR-042 §5).
      range(
          from,
          parameters,
          "(SELECT COUNT(a) FROM SessionAppointment a JOIN a.session s WHERE a.status = :scheduled"
              + " AND a.statRecorded = FALSE AND "
              + sessions
              + ") + (SELECT COALESCE(SUM(m.appointmentCount), 0) FROM SessionAppointmentSummary m,"
              + " Session s WHERE m.sessionId = s.id AND "
              + sessions
              + ")",
          "appointments",
          usage.appointments());
      parameters.put("scheduled", SessionAppointment.Status.SCHEDULED);
    }
    cases(from, parameters, sessions, "activeCases", ACTIVE_CASE, usage.activeCases());
    cases(from, parameters, sessions, "closedCases", CLOSED_CASE, usage.closedCases());
    if (usage.groupChat() != null) {
      from.append(usage.groupChat() ? " AND " : " AND NOT ")
          .append(whose.contains("consultant") ? CONSULTANT_IN_GROUP_CHAT : ASKER_IN_GROUP_CHAT);
      if (whose.contains("consultant")) {
        parameters.put("internalGroup", ConversationType.INTERNAL_GROUP);
      }
    }
  }

  private static void cases(
      StringBuilder from,
      Map<String, Object> parameters,
      CharSequence sessions,
      String name,
      List<SessionStatus> statuses,
      Range range) {
    if (!range.isEmpty()) {
      range(
          from,
          parameters,
          "(SELECT COUNT(s) FROM Session s WHERE s.status IN :" + name + " AND " + sessions + ")",
          name,
          range);
      parameters.put(name, statuses);
    }
  }

  private static void range(
      StringBuilder from, Map<String, Object> parameters, String number, String name, Range range) {
    if (range.min() != null) {
      from.append(" AND ").append(number).append(" >= :").append(name).append("Min");
      parameters.put(name + "Min", range.min().longValue());
    }
    if (range.max() != null) {
      from.append(" AND ").append(number).append(" <= :").append(name).append("Max");
      parameters.put(name + "Max", range.max().longValue());
    }
  }

  private static void checkPostcodes(List<String> prefixes) {
    if (prefixes != null && !prefixes.stream().allMatch(p -> POSTCODE.matcher(p).matches())) {
      throw new BadRequestException("a postcode must be one to five digits");
    }
  }

  private void registration(
      StringBuilder from, Map<String, Object> parameters, Registration wanted, Long tenantId) {
    if (wanted.ageFrom() != null) {
      from.append(" AND s.userAge >= :ageFrom");
      parameters.put("ageFrom", wanted.ageFrom());
    }
    if (wanted.ageTo() != null) {
      from.append(" AND s.userAge <= :ageTo");
      parameters.put("ageTo", wanted.ageTo());
    }
    oneOf(from, parameters, "s.userGender", "genders", wanted.genders());
    oneOf(from, parameters, "s.counsellingRelation", "relations", wanted.relations());
    if (!Registration.isEmpty(wanted.topics())) {
      var topicIds = agencyFinder.topicIds(tenantId, wanted.topics());
      if (topicIds.isEmpty()) {
        from.append(" AND 1 = 0");
      } else {
        from.append(" AND s.mainTopicId IN :topicIds");
        parameters.put("topicIds", topicIds);
      }
    }
    if (!Registration.isEmpty(wanted.postcodes())) {
      checkPostcodes(wanted.postcodes());
      from.append(" AND s.postcode <> :dummyPostcode AND (");
      parameters.put("dummyPostcode", DUMMY_POSTCODE);
      for (int i = 0; i < wanted.postcodes().size(); i++) {
        var prefix = wanted.postcodes().get(i);
        from.append(i == 0 ? "" : " OR ").append("s.postcode LIKE :postcode").append(i);
        parameters.put("postcode" + i, prefix + "%");
      }
      from.append(")");
    }
  }

  private static void oneOf(
      StringBuilder from,
      Map<String, Object> parameters,
      String field,
      String name,
      List<String> values) {
    if (!Registration.isEmpty(values)) {
      from.append(" AND LOWER(").append(field).append(") IN :").append(name);
      parameters.put(name, AddonAgencyFinder.lowerCase(values));
    }
  }

  /** Accounts without an address hold none or a made-up one with the dummy suffix. */
  private void email(StringBuilder from, Map<String, Object> parameters, boolean given) {
    from.append(given ? " AND " : " AND NOT ").append("(TRIM(COALESCE(u.email, '')) <> ''");
    if (emailDummySuffix != null && !emailDummySuffix.isBlank()) {
      from.append(" AND LOWER(TRIM(u.email)) NOT LIKE :dummyEmail ESCAPE '!'");
      parameters.put(
          "dummyEmail",
          "%" + AddonAgencyFinder.lowerCase(emailDummySuffix).replaceAll("([!%_])", "!$1"));
    }
    from.append(")");
  }

  /**
   * What holds for every account: its tenant, that it is in use, when it was registered and when it
   * was last used.
   */
  private static void account(
      StringBuilder from, Map<String, Object> parameters, AddonAudienceQuery query, String id) {
    tenant(from, "u", query);
    parameters.put("tenantId", query.tenantId());
    from.append(" AND (u.deletionLifecycleState IS NULL OR u.deletionLifecycleState = :active)");
    parameters.put("active", DeletionLifecycleState.ACTIVE);
    period(
        from,
        parameters,
        "u.createDate",
        "registered",
        query.registeredFrom(),
        query.registeredUntil());
    if (query.lastUsedFrom() != null || query.lastUsedUntil() != null) {
      from.append(
              " AND EXISTS (SELECT l.identityId FROM AccountLastActivity l WHERE l.identityId = ")
          .append(id);
      period(
          from,
          parameters,
          "l.lastActivity",
          "lastUsed",
          query.lastUsedFrom(),
          query.lastUsedUntil());
      from.append(")");
    }
  }

  private static void tenant(StringBuilder from, String alias, AddonAudienceQuery query) {
    from.append(" AND (").append(alias).append(".tenantId = :tenantId");
    if (LEGACY_TENANT.equals(query.tenantId())) {
      from.append(" OR ").append(alias).append(".tenantId IS NULL");
    }
    from.append(")");
  }

  private static void period(
      StringBuilder from,
      Map<String, Object> parameters,
      String field,
      String name,
      Instant start,
      Instant end) {
    if (start != null) {
      from.append(" AND ").append(field).append(" >= :").append(name).append("From");
      parameters.put(name + "From", utc(start));
    }
    if (end != null) {
      from.append(" AND ").append(field).append(" < :").append(name).append("Until");
      parameters.put(name + "Until", utc(end));
    }
  }

  private static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static boolean hasAgencies(AddonAudienceQuery query) {
    return (query.agencyIds() != null && !query.agencyIds().isEmpty())
        || (query.agency() != null && !query.agency().isEmpty());
  }

  private static boolean concernsSession(AddonAudienceQuery query) {
    return hasAgencies(query)
        || query.enquiryFrom() != null
        || query.enquiryUntil() != null
        || query.accepted() != null
        || hasRegistration(query);
  }

  private static boolean hasRegistration(AddonAudienceQuery query) {
    return query.registration() != null && !query.registration().isEmpty();
  }

  private <T> TypedQuery<T> bind(Condition condition, String jpql, Class<T> type) {
    var typed = entityManager.createQuery(jpql, type);
    condition.parameters().forEach(typed::setParameter);
    return typed;
  }

  /** The built query: fixed text and parameter names only, every value is a bound parameter. */
  private record Condition(String id, String from, Map<String, Object> parameters) {}
}
