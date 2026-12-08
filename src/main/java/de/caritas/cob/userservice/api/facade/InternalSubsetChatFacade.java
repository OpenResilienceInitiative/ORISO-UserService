package de.caritas.cob.userservice.api.facade;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalChatRecipientAgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalChatRecipientDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalSubsetChatDTO;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.MatrixIds;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.chat.GroupChatFeatureGate;
import de.caritas.cob.userservice.api.service.chat.InternalGroupChatRecipientScope;
import de.caritas.cob.userservice.api.service.chat.InternalGroupChatRecipientScopeResolver;
import de.caritas.cob.userservice.api.service.chat.MemberSetLock;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * A message to a subset of colleagues goes into its own encrypted room that holds exactly the
 * caller and the selected colleagues (ORISO-UserService#1418, decision on ORISO-Frontend#1269). It
 * never falls back to a broader room: a colleague outside the Träger's recipient scope refuses the
 * whole request, and a room is only reused when its members are, in the database and live in
 * Matrix, exactly the selection.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InternalSubsetChatFacade {

  /** The room to write to, and whether this call created it. */
  public record OpenedRoom(String matrixRoomId, Long chatId, boolean created) {}

  private final @NonNull MatrixConfig matrixConfig;
  private final @NonNull GroupChatFeatureGate featureGate;
  private final @NonNull InternalGroupChatRecipientScopeResolver recipientScopes;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull AdminRepository adminRepository;
  private final @NonNull ChatRepository chatRepository;
  private final @NonNull GroupChatParticipantRepository participantRepository;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull MemberSetLock memberSetLock;
  private final @NonNull CreateChatFacade createChatFacade;

  private final @NonNull AgencyService agencyService;
  private final @NonNull TenantService tenantService;

  @Value("${multitenancy.enabled:true}")
  private boolean multitenancy;

  public OpenedRoom open(InternalSubsetChatDTO request, Consultant creator) {
    return open(request, creator, false);
  }

  public OpenedRoom openAppointment(InternalSubsetChatDTO request, Consultant creator) {
    return open(request, creator, true);
  }

  private OpenedRoom open(InternalSubsetChatDTO request, Consultant creator, boolean appointment) {
    requireEncryption();
    var colleagueIds = colleagueIdsOf(request, creator);
    var looked = lookUp(colleagueIds);
    var scope = recipientScopes.resolve(creator.getTenantId());
    var agencyId = resolveAgencyId(request, creator, looked, scope);
    featureGate.requireEnabled(creator, ChatDTO.builder().agencyId(agencyId).build());

    requireInsideScope(creator, looked, scope, agencyId);
    var colleagues = requireChatIdentity(looked);

    var memberIds = new LinkedHashSet<String>();
    memberIds.add(creator.getId());
    memberIds.addAll(colleagueIds);
    var matrixIds = new LinkedHashSet<String>();
    matrixIds.add(creator.getMatrixUserId());
    colleagues.forEach(colleague -> matrixIds.add(colleague.getMatrixUserId()));

    // Find-or-create is one step per member set, across replicas: of two simultaneous requests for
    // the same people the second one finds the first one's room.
    try (var ignored = memberSetLock.acquire(memberIds)) {
      var reusable =
          appointment ? Optional.<Chat>empty() : findReusableRoom(creator, memberIds, matrixIds);
      if (reusable.isPresent()) {
        return new OpenedRoom(reusable.get().getMatrixRoomId(), reusable.get().getId(), false);
      }
      var chatDto =
          ChatDTO.builder()
              .topic(topicOf(request, creator, colleagues))
              .agencyId(agencyId)
              .hintMessage("")
              .build();
      var created =
          appointment
              ? createChatFacade.createAppointmentChat(chatDto, creator, colleagues)
              : createChatFacade.createMembersOnlyChat(chatDto, creator, colleagues);
      return new OpenedRoom(created.response().getMatrixRoomId(), created.chatId(), true);
    }
  }

  public List<InternalChatRecipientDTO> recipients(Consultant creator, Long agencyId) {
    requireEncryption();
    requireAgency(creator, agencyId);
    featureGate.requireEnabled(creator, ChatDTO.builder().agencyId(agencyId).build());
    var scope = recipientScopes.resolve(creator.getTenantId());
    var candidates =
        TenantContext.supplyAcrossTenants(
            consultantRepository
                ::findByDeleteDateIsNullAndManagedPausedFalseAndMatrixUserIdIsNotNull);
    var eligible =
        candidates.stream()
            .filter(candidate -> !candidate.getId().equals(creator.getId()))
            .filter(candidate -> MatrixIds.isUserId(candidate.getMatrixUserId()))
            .filter(candidate -> permits(creator, candidate, scope, agencyId))
            .sorted(
                Comparator.comparing(
                        InternalSubsetChatFacade::nameOf, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Consultant::getId))
            .toList();
    var centreIdsByTenant = new HashMap<Long, Set<Long>>();
    for (var candidate : eligible) {
      var centreIds =
          centreIdsByTenant.computeIfAbsent(
              candidate.getTenantId(), ignored -> new LinkedHashSet<>());
      candidate.getConsultantAgencies().forEach(relation -> centreIds.add(relation.getAgencyId()));
    }
    var centres = new HashMap<Long, InternalChatRecipientAgencyDTO>();
    var tenants = new HashMap<Long, String>();
    centreIdsByTenant.forEach(
        (tenantId, centreIds) -> {
          if (!centreIds.isEmpty()) {
            agencyService
                .getPublicAgenciesForTenant(tenantId, List.copyOf(centreIds))
                .forEach(
                    centre ->
                        centres.put(
                            centre.getId(),
                            new InternalChatRecipientAgencyDTO()
                                .id(centre.getId())
                                .name(centre.getName())));
          }
          var tenant =
              tenantId == null
                  ? (!multitenancy ? tenantService.getSingleTenancyTenantDataFresh() : null)
                  : tenantService.getRestrictedTenantData(tenantId);
          tenants.put(tenantId, tenant == null ? null : tenant.getName());
        });
    return eligible.stream()
        .map(
            candidate ->
                new InternalChatRecipientDTO()
                    .consultantId(candidate.getId())
                    .displayName(nameOf(candidate))
                    .tenantName(tenants.get(candidate.getTenantId()))
                    .agencies(
                        candidate.getConsultantAgencies().stream()
                            .map(relation -> centres.get(relation.getAgencyId()))
                            .filter(Objects::nonNull)
                            .sorted(Comparator.comparing(InternalChatRecipientAgencyDTO::getId))
                            .toList()))
        .toList();
  }

  /**
   * The colleagues {@link #open} would accept for a room with {@code creator} alone
   * (ORISO-Frontend#2305), by the same rule as {@link #open}: encryption on, the colleague has a
   * Matrix account, and the centre {@link #open} picks for the two ({@link #centreFor}) has
   * internal chats switched on and keeps the colleague inside the recipient scope. Answers without
   * touching Matrix, so the calendar can offer an on-site appointment only where no chat is
   * possible.
   *
   * <p>A switch that cannot be read (for example the TenantService is down) fails the answer; it
   * never counts as switched off, so a passing outage is not reported as "no chat possible".
   */
  public Set<String> reachableColleagues(Consultant creator, Collection<Consultant> colleagues) {
    if (!matrixConfig.isEncryptionEnabled()) {
      return Set.of();
    }
    var centres = centresOf(creator);
    if (centres.isEmpty()) {
      return Set.of();
    }
    var scope = recipientScopes.resolve(creator.getTenantId());
    var switchedOn = new HashMap<Long, Boolean>();
    var reachable = new LinkedHashSet<String>();
    for (var colleague : colleagues) {
      if (colleague == null || !MatrixIds.isUserId(colleague.getMatrixUserId())) {
        continue;
      }
      var centre = centreFor(creator, List.of(colleague), scope, centres);
      if (permits(creator, colleague, scope, centre)
          && switchedOn.computeIfAbsent(centre, id -> featureEnabled(creator, id))) {
        reachable.add(colleague.getId());
      }
    }
    return reachable;
  }

  /** Switched off answers false; any other failure (the switch is unknown) propagates. */
  private boolean featureEnabled(Consultant creator, Long agencyId) {
    try {
      featureGate.requireEnabled(creator, ChatDTO.builder().agencyId(agencyId).build());
      return true;
    } catch (ForbiddenException switchedOff) {
      return false;
    }
  }

  /**
   * The tenant and centre switch for internal group chats, for a room anchored to {@code anchor}.
   */
  void requireFeatureEnabled(Consultant anchor, Long agencyId) {
    featureGate.requireEnabled(anchor, ChatDTO.builder().agencyId(agencyId).build());
  }

  /**
   * Whether {@code colleague} may be in a room anchored to {@code anchor} and {@code agencyId}: the
   * same rule as for a new chat (ORISO-UserService#1580). For an existing room the anchor is its
   * owner and its counselling centre, never the person who asks.
   */
  boolean permitsRecipient(Consultant anchor, Consultant colleague, Long agencyId) {
    return permits(anchor, colleague, recipientScopes.resolve(anchor.getTenantId()), agencyId);
  }

  private boolean permits(
      Consultant creator,
      Consultant colleague,
      InternalGroupChatRecipientScope scope,
      Long agencyId) {
    if (colleague == null || colleague.isManagedPaused()) {
      return false;
    }
    if (colleague.getTenantId() == null
        && TenantContext.supplyAcrossTenants(
            () ->
                adminRepository.existsByIdAndTenantIdIsNullAndTypeAndManagedPausedFalse(
                    colleague.getId(), AdminType.SUPER))) {
      return true;
    }
    if (!scope.permits(creator, colleague, agencyId, multitenancy)) {
      return false;
    }
    return scope != InternalGroupChatRecipientScope.PLATFORM
        || Objects.equals(creator.getTenantId(), colleague.getTenantId())
        || recipientScopes.resolve(colleague.getTenantId())
            == InternalGroupChatRecipientScope.PLATFORM;
  }

  private static void requireAgency(Consultant creator, Long agencyId) {
    if (agencyId == null || !creator.isInAgency(agencyId)) {
      throw new ForbiddenException("The caller is not a counsellor of this counselling centre");
    }
  }

  void requireEncryption() {
    if (!matrixConfig.isEncryptionEnabled()) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.INTERNAL_CHAT_ENCRYPTION_REQUIRED,
          HttpStatus.SERVICE_UNAVAILABLE);
    }
  }

  private static Set<String> colleagueIdsOf(InternalSubsetChatDTO request, Consultant creator) {
    var ids = new LinkedHashSet<String>();
    if (request.getConsultantIds() != null) {
      for (String id : request.getConsultantIds()) {
        // A selection is never shortened silently: an entry that names nobody refuses the request.
        if (id == null || id.isBlank()) {
          throw new CustomValidationHttpStatusException(
              HttpStatusExceptionReason.INTERNAL_CHAT_RECIPIENT_UNKNOWN);
        }
        if (!id.equals(creator.getId())) {
          ids.add(id);
        }
      }
    }
    if (ids.isEmpty()) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.INTERNAL_CHAT_RECIPIENTS_REQUIRED);
    }
    return ids;
  }

  /**
   * The centre the chat is created for: the named one, else the lowest-numbered centre of the
   * caller that the whole selection is within the recipient scope for, else the lowest-numbered
   * centre (which the scope check then refuses). The scope is always checked against this centre.
   */
  private Long resolveAgencyId(
      InternalSubsetChatDTO request,
      Consultant creator,
      Map<String, Consultant> looked,
      InternalGroupChatRecipientScope scope) {
    if (request.getAgencyId() != null) {
      requireAgency(creator, request.getAgencyId());
      return request.getAgencyId();
    }
    var centres = centresOf(creator);
    if (centres.isEmpty()) {
      throw new BadRequestException("The caller is not assigned to any counselling centre");
    }
    return centreFor(creator, looked.values(), scope, centres);
  }

  /** The creator's counselling centres, by id. */
  private static List<Long> centresOf(Consultant creator) {
    return creator.getConsultantAgencies() == null
        ? List.of()
        : creator.getConsultantAgencies().stream()
            .map(agency -> agency.getAgencyId())
            .filter(java.util.Objects::nonNull)
            .distinct()
            .sorted(Comparator.naturalOrder())
            .toList();
  }

  /**
   * The centre a room without a requested centre is anchored to: the first of {@code centres} that
   * admits every colleague, else the first one. {@link #open} and {@link #reachableColleagues} both
   * use it, so the calendar never offers a chat that opening it would refuse.
   */
  private Long centreFor(
      Consultant creator,
      Collection<Consultant> colleagues,
      InternalGroupChatRecipientScope scope,
      List<Long> centres) {
    return centres.stream()
        .filter(centre -> colleagues.stream().allMatch(c -> permits(creator, c, scope, centre)))
        .findFirst()
        .orElse(centres.get(0));
  }

  /** The selected consultants by id; {@code null} for an id that is not an active consultant. */
  private Map<String, Consultant> lookUp(Set<String> colleagueIds) {
    var looked = new LinkedHashMap<String, Consultant>();
    for (String id : colleagueIds) {
      looked.put(
          id,
          TenantContext.supplyAcrossTenants(
                  () -> consultantRepository.findByIdAndDeleteDateIsNull(id))
              .orElse(null));
    }
    return looked;
  }

  /**
   * One colleague outside the scope refuses the whole request. An id that is no active consultant
   * answers exactly like one outside the scope, so the answer does not tell whether a consultant of
   * another Träger exists.
   */
  private void requireInsideScope(
      Consultant creator,
      Map<String, Consultant> looked,
      InternalGroupChatRecipientScope scope,
      Long agencyId) {
    looked.forEach(
        (id, colleague) -> {
          if (!permits(creator, colleague, scope, agencyId)) {
            log.info("A selected colleague is outside the recipient scope {}", scope);
            throw new CustomValidationHttpStatusException(
                HttpStatusExceptionReason.INTERNAL_CHAT_RECIPIENT_OUT_OF_SCOPE,
                HttpStatus.FORBIDDEN);
          }
        });
  }

  /** A colleague the caller may pick, but who cannot join a room, is reported, never skipped. */
  private static List<Consultant> requireChatIdentity(Map<String, Consultant> looked) {
    var colleagues = new ArrayList<Consultant>();
    for (Consultant colleague : looked.values()) {
      if (!MatrixIds.isUserId(colleague.getMatrixUserId())) {
        throw new CustomValidationHttpStatusException(
            HttpStatusExceptionReason.INTERNAL_CHAT_RECIPIENT_UNKNOWN);
      }
      colleagues.add(colleague);
    }
    return colleagues;
  }

  /**
   * A members-only internal chat whose participants are exactly {@code memberIds} <em>and</em>
   * whose Matrix room holds exactly the matching Matrix accounts right now. Matrix is the source of
   * truth for who can read; the participants table is only a snapshot, so a room that gained or
   * lost anyone since is not reused.
   */
  private Optional<Chat> findReusableRoom(
      Consultant creator, Set<String> memberIds, Set<String> matrixIds) {
    var seriesIds =
        participantRepository.findSeriesIdsWithExactParticipants(
            creator.getId(), memberIds, memberIds.size());
    if (seriesIds.isEmpty()) {
      return Optional.empty();
    }
    var candidates = TenantContext.supplyAcrossTenants(() -> chatRepository.findAllById(seriesIds));
    var someRoomCouldNotBeRead = false;
    for (Chat chat : candidates) {
      if (!chat.isAppointmentRoom()
          && chat.isMembersOnly()
          && chat.isActive()
          && ChatConverter.conversationTypeOf(chat) == ConversationType.INTERNAL_GROUP
          && MatrixIds.isRoomId(chat.getMatrixRoomId())) {
        var holdsExactly = roomHoldsExactly(chat.getMatrixRoomId(), matrixIds);
        if (holdsExactly == null) {
          // Keep looking: a later candidate may hold exactly these people.
          someRoomCouldNotBeRead = true;
        } else if (holdsExactly) {
          return Optional.of(chat);
        }
      }
    }
    if (someRoomCouldNotBeRead) {
      // Unknown is not "different": no candidate matched and one could not be read, so a second
      // room for the same people could split their history. Ask the caller to try again once
      // Matrix answers.
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.INTERNAL_CHAT_BUSY, HttpStatus.SERVICE_UNAVAILABLE);
    }
    return Optional.empty();
  }

  /**
   * Whether the room holds exactly the matching Matrix accounts, or {@code null} when its members
   * cannot be read. Every account in the room, mapped or not, counts: a user of a foreign
   * homeserver, a deleted consultant or any other stranger makes the room unfit. Only the
   * configured technical admin, which the platform adds to rooms for administration, is ignored.
   */
  private Boolean roomHoldsExactly(String matrixRoomId, Set<String> matrixIds) {
    var joined = matrixSynapseService.getRoomMembers(matrixRoomId);
    if (joined.isEmpty()) {
      return null;
    }
    var admin = "@" + matrixConfig.getAdminUsername() + ":" + matrixConfig.getServerName();
    var present = new java.util.HashSet<>(joined.get());
    present.remove(admin);
    return present.equals(matrixIds);
  }

  /** The given topic, else the members' names, within the length a chat topic may have. */
  private static String topicOf(
      InternalSubsetChatDTO request, Consultant creator, List<Consultant> colleagues) {
    if (request.getTopic() != null && !request.getTopic().isBlank()) {
      return request.getTopic().strip();
    }
    var names = new ArrayList<String>();
    names.add(nameOf(creator));
    colleagues.forEach(colleague -> names.add(nameOf(colleague)));
    var joined = String.join(", ", names);
    return joined.length() <= UserHelper.CHAT_TOPIC_MAX_LENGTH
        ? joined
        : joined.substring(0, UserHelper.CHAT_TOPIC_MAX_LENGTH - 1) + "…";
  }

  private static String nameOf(Consultant consultant) {
    var internal = consultant.getInternalDisplayNameOrFallback();
    return internal != null && !internal.isBlank() ? internal : consultant.getFullName();
  }
}
