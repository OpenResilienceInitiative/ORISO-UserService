package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.CallDeclineReplyCode;
import de.caritas.cob.userservice.api.adapters.web.dto.CallKnockDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CallKnockStatus;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateDirectLinkDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateSessionDirectInvitationDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DeclineCallKnockDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DirectInvitationAppointmentDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DirectInvitationAppointmentInputDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkConversationDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkMedium;
import de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkStaffJoinDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.RenewDirectInvitationDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateDirectLinkDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.agencyinvitelink.CounsellorDirectLinkService;
import de.caritas.cob.userservice.api.service.agencyinvitelink.CounsellorDirectLinkService.CreateCommand;
import de.caritas.cob.userservice.api.service.agencyinvitelink.CounsellorDirectLinkService.SessionInvitationCommand;
import de.caritas.cob.userservice.api.service.agencyinvitelink.CounsellorDirectLinkService.UpdateCommand;
import de.caritas.cob.userservice.api.service.agencyinvitelink.DirectCallKnockService;
import de.caritas.cob.userservice.api.service.agencyinvitelink.DirectInvitationAccessMode;
import de.caritas.cob.userservice.api.service.agencyinvitelink.DirectInvitationService;
import de.caritas.cob.userservice.api.service.agencyinvitelink.InviteLinkChatType;
import de.caritas.cob.userservice.api.service.agencyinvitelink.InviteLinkStatus;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

/**
 * Serves the direct-link operations of {@code UsersApi} (#1475). Like {@link
 * IdentitySuggestionControllerDelegate}, it is called from {@link UserController} because the
 * generated interface owns the paths.
 */
@Service
@RequiredArgsConstructor
public class DirectLinkControllerDelegate {

  private final @NonNull CounsellorDirectLinkService service;
  private final @NonNull DirectInvitationService invitations;
  private final @NonNull UserAccountService userAccountService;
  private final @NonNull TopicService topicService;
  private static final UsernameTranscoder USERNAMES = new UsernameTranscoder();

  private final @NonNull DirectCallKnockService knockService;
  private final @NonNull de.caritas.cob.userservice.api.service.chat.GroupWaitingRoomService
      waitingRooms;
  private final @NonNull UserRepository userRepository;
  private final @NonNull de.caritas.cob.userservice.api.service.temporaryaccount
          .TemporaryAccountService
      temporaryAccountService;
  private final @NonNull de.caritas.cob.userservice.api.service.session.SessionConsentService
      consents;
  private final @NonNull de.caritas.cob.userservice.api.service.agencyinvitelink
          .DirectLinkStaffJoinService
      staffJoin;
  private final @NonNull de.caritas.cob.userservice.api.port.out.ConsultantRepository
      consultantRepository;

  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.TemporaryAccountDTO>
      getOwnTemporaryAccount() {
    return ResponseEntity.ok(
        temporaryAccountService.own(userAccountService.retrieveValidatedUser()));
  }

  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.TemporaryAccountDTO>
      decideTemporaryAccountMessageRetention(
          de.caritas.cob.userservice.api.adapters.web.dto.TemporaryAccountRetentionDecisionDTO
              decision) {
    if (decision == null || decision.getKeepMessages() == null) {
      throw new de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException(
          "keepMessages is required");
    }
    return ResponseEntity.ok(
        temporaryAccountService.decide(
            userAccountService.retrieveValidatedUser(), decision.getKeepMessages()));
  }

  @Value("${app.base.url}")
  private String appBaseUrl;

  ResponseEntity<List<DirectLinkDTO>> getOwnDirectLinks() {
    var owner = userAccountService.retrieveValidatedConsultant();
    var topics = topicService.getAllTopicsMap();
    var links = service.listOwn(owner);
    // One query for every appointment of the list, not one per link.
    var appointments = invitations.appointmentsOf(links);
    return ResponseEntity.ok(
        links.stream()
            .map(
                l ->
                    toDto(
                        l,
                        topics,
                        Optional.ofNullable(
                            l.getAppointmentId() == null
                                ? null
                                : appointments.get(l.getAppointmentId()))))
            .toList());
  }

  ResponseEntity<DirectLinkDTO> createDirectLink(CreateDirectLinkDTO body) {
    if (body == null) {
      throw new BadRequestException("Request body is required");
    }
    var owner = userAccountService.retrieveValidatedConsultant();
    var link =
        service.create(
            owner,
            new CreateCommand(
                body.getMedium() == null
                    ? null
                    : InviteLinkChatType.valueOf(body.getMedium().name()),
                body.getTopicId(),
                body.getName(),
                body.getTemporary(),
                body.getAgencyId(),
                toUtc(body.getScheduledAt()),
                startOf(body.getAppointment()),
                endOf(body.getAppointment()),
                body.getValidityAfterEndMinutes(),
                accessMode(body.getAccessMode()),
                body.getKnock(),
                guestAccountMode(body.getGuestAccountMode())));
    return new ResponseEntity<>(toDto(link, topicService.getAllTopicsMap()), HttpStatus.CREATED);
  }

  ResponseEntity<DirectLinkDTO> updateDirectLink(Long linkId, UpdateDirectLinkDTO body) {
    var owner = userAccountService.retrieveValidatedConsultant();
    var cmd =
        body == null
            ? null
            : new UpdateCommand(
                body.getName(),
                body.getTopicId(),
                body.getTemporary(),
                body.getActive(),
                toUtc(body.getScheduledAt()),
                Boolean.TRUE.equals(body.getClearScheduledAt()),
                startOf(body.getAppointment()),
                endOf(body.getAppointment()),
                body.getValidityAfterEndMinutes(),
                accessMode(body.getAccessMode()),
                body.getKnock(),
                guestAccountMode(body.getGuestAccountMode()));
    var link = service.update(owner, linkId, cmd);
    return ResponseEntity.ok(toDto(link, topicService.getAllTopicsMap()));
  }

  /** "Neuen Link senden" (ORISO-Frontend#2252). */
  ResponseEntity<DirectLinkDTO> renewDirectInvitation(Long linkId, RenewDirectInvitationDTO body) {
    var link =
        invitations.renew(
            userAccountService.retrieveValidatedConsultant(),
            linkId,
            body == null ? null : body.getValidityAfterEndMinutes());
    return ResponseEntity.ok(toDto(link, topicService.getAllTopicsMap()));
  }

  /** "Neuen Link anfragen" (ORISO-Frontend#2252). */
  ResponseEntity<Void> requestDirectInvitationRenewal(String token) {
    invitations.requestRenewal(token, userAccountService.retrieveValidatedUser());
    return ResponseEntity.noContent().build();
  }

  /** "Weitere Personen per Link einladen" from a 1:1 (ORISO-Frontend#2252). */
  ResponseEntity<DirectLinkDTO> createSessionDirectInvitation(
      Long sessionId, CreateSessionDirectInvitationDTO body) {
    if (body == null) {
      throw new BadRequestException("Request body is required");
    }
    var link =
        service.createForSession(
            userAccountService.retrieveValidatedConsultant(),
            sessionId,
            new SessionInvitationCommand(
                body.getAppointmentId(),
                startOf(body.getAppointment()),
                endOf(body.getAppointment()),
                body.getMedium() == null
                    ? null
                    : InviteLinkChatType.valueOf(body.getMedium().name()),
                body.getName(),
                body.getValidityAfterEndMinutes(),
                accessMode(body.getAccessMode()),
                body.getKnock(),
                guestAccountMode(body.getGuestAccountMode())));
    return new ResponseEntity<>(toDto(link, topicService.getAllTopicsMap()), HttpStatus.CREATED);
  }

  private static de.caritas.cob.userservice.api.model.GuestAccountMode guestAccountMode(
      de.caritas.cob.userservice.api.adapters.web.dto.GuestAccountMode mode) {
    return mode == null
        ? null
        : de.caritas.cob.userservice.api.model.GuestAccountMode.valueOf(mode.name());
  }

  private static DirectInvitationAccessMode accessMode(
      de.caritas.cob.userservice.api.adapters.web.dto.DirectInvitationAccessMode mode) {
    return mode == null ? null : DirectInvitationAccessMode.valueOf(mode.name());
  }

  ResponseEntity<Void> deleteDirectLink(Long linkId) {
    service.delete(userAccountService.retrieveValidatedConsultant(), linkId);
    return ResponseEntity.noContent().build();
  }

  ResponseEntity<DirectLinkConversationDTO> startDirectLinkConversation(String token) {
    var person = userAccountService.retrieveValidatedUser();
    var started = service.startConversation(token, person);
    var dto =
        new DirectLinkConversationDTO()
            .sessionId(started.sessionId())
            .matrixRoomId(started.matrixRoomId())
            .medium(DirectLinkMedium.valueOf(started.medium().name()))
            .admission(DirectLinkConversationDTO.AdmissionEnum.valueOf(started.admission().name()))
            .created(started.created())
            .knockId(started.knockId())
            .knockStatus(
                started.knockStatus() == null
                    ? null
                    : CallKnockStatus.valueOf(started.knockStatus()))
            .callAdmitted(started.callAdmitted())
            .appointmentConversation(started.appointmentConversation() ? true : null)
            /* FE#2252 decision B: only the owner can read the session itself, so a joiner of a
            shared conversation learns here whether their own consent is still open. */
            .consentRequired(
                started.appointmentConversation()
                    ? consents.consentRequired(started.sessionId(), person.getUserId())
                    : null)
            .callOpensAt(
                started.callOpensAt() == null
                    ? null
                    : started.callOpensAt().atOffset(ZoneOffset.UTC));
    return new ResponseEntity<>(dto, started.created() ? HttpStatus.CREATED : HttpStatus.OK);
  }

  /**
   * ORISO-Frontend#2356: a counsellor who holds the link joins its running call. The caller is
   * checked as a counsellor of their own Träger here; the service then works across Träger.
   */
  ResponseEntity<DirectLinkStaffJoinDTO> joinDirectLinkCallAsCounsellor(
      String token, Long waitingFor) {
    var counsellor = userAccountService.retrieveValidatedConsultant();
    var join = staffJoin.join(token, counsellor.getId(), waitingFor);
    return ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(
            new DirectLinkStaffJoinDTO()
                .outcome(DirectLinkStaffJoinDTO.OutcomeEnum.valueOf(join.outcome().name()))
                .medium(DirectLinkMedium.valueOf(join.medium().name()))
                .sessionId(join.sessionId())
                .knockId(join.knockId())
                .knockStatus(
                    join.knockStatus() == null
                        ? null
                        : CallKnockStatus.valueOf(join.knockStatus().name()))
                .sourceRoomId(join.sourceRoomId())
                .callId(join.callId())
                .callRoomId(join.callRoomId())
                .guestMatrixUserId(join.guestMatrixUserId()));
  }

  ResponseEntity<Void> leaveDirectLinkCallWaitingAsCounsellor(String token) {
    staffJoin.leave(token, userAccountService.retrieveValidatedConsultant().getId());
    return ResponseEntity.noContent().build();
  }

  ResponseEntity<List<CallKnockDTO>> getPendingCallKnocks(Long sessionId, String matrixRoomId) {
    var consultant = userAccountService.retrieveValidatedConsultant();
    return ResponseEntity.ok(
        toKnockDtos(knockService.pendingFor(consultant, sessionId, matrixRoomId)));
  }

  ResponseEntity<List<CallKnockDTO>> admitAllCallKnocks(Long sessionId, String matrixRoomId) {
    var consultant = userAccountService.retrieveValidatedConsultant();
    return ResponseEntity.ok(
        toKnockDtos(knockService.admitAll(consultant, sessionId, matrixRoomId)));
  }

  ResponseEntity<CallKnockDTO> admitCallKnock(Long knockId) {
    var consultant = userAccountService.retrieveValidatedConsultant();
    return ResponseEntity.ok(toKnockDto(knockService.admit(knockId, consultant)));
  }

  ResponseEntity<CallKnockDTO> declineCallKnock(Long knockId, DeclineCallKnockDTO decline) {
    var consultant = userAccountService.retrieveValidatedConsultant();
    var reply =
        decline == null || decline.getReplyCode() == null
            ? null
            : GroupChatJoinRequest.DeclineReply.valueOf(decline.getReplyCode().name());
    return ResponseEntity.ok(
        toKnockDto(
            knockService.decline(
                knockId, consultant, reply, decline == null ? null : decline.getCallBackAt())));
  }

  /** ORISO-Frontend#2237: the caller waits in a group's waiting room. */
  ResponseEntity<CallKnockDTO> waitInGroupChat(Long chatId) {
    var user = userAccountService.retrieveValidatedUser();
    return ResponseEntity.ok(toKnockDto(waitingRooms.waitIn(chatId, user)));
  }

  ResponseEntity<CallKnockDTO> getOwnCallKnock(Long knockId) {
    var user = userAccountService.retrieveValidatedUser();
    return ResponseEntity.ok(toKnockDto(knockService.getOwn(knockId, user)));
  }

  ResponseEntity<CallKnockDTO> getOwnCallKnockForSession(Long sessionId) {
    var user = userAccountService.retrieveValidatedUser();
    return ResponseEntity.ok(toKnockDto(knockService.ownFor(sessionId, user)));
  }

  ResponseEntity<CallKnockDTO> cancelOwnCallKnock(Long knockId) {
    var user = userAccountService.retrieveValidatedUser();
    return ResponseEntity.ok(toKnockDto(knockService.cancelOwn(knockId, user)));
  }

  /** One user lookup for the whole list. */
  private List<CallKnockDTO> toKnockDtos(List<GroupChatJoinRequest> knocks) {
    var ids = knocks.stream().map(GroupChatJoinRequest::getUserId).distinct().toList();
    var people = new HashMap<String, User>();
    userRepository.findAllById(ids).forEach(u -> people.put(u.getUserId(), u));
    return knocks.stream()
        .map(
            k ->
                k.getVia() == GroupChatJoinRequest.Via.STAFF_LINK
                    ? toKnockDto(k, null)
                        .displayName(counsellorName(k.getUserId()))
                        .counsellor(true)
                    : toKnockDto(k, people.get(k.getUserId())))
        .toList();
  }

  private CallKnockDTO toKnockDto(GroupChatJoinRequest knock) {
    if (knock.getVia() == GroupChatJoinRequest.Via.STAFF_LINK) {
      return toKnockDto(knock, null)
          .displayName(counsellorName(knock.getUserId()))
          .counsellor(true);
    }
    var person =
        knock.getUserId() == null ? null : userRepository.findById(knock.getUserId()).orElse(null);
    return toKnockDto(knock, person);
  }

  /**
   * ORISO-Frontend#2356: who knocks as a counsellor. They may work for another Träger, so the
   * lookup crosses Träger on purpose, and only the public display name leaves it.
   */
  private String counsellorName(String consultantId) {
    if (consultantId == null) {
      return null;
    }
    return de.caritas.cob.userservice.api.tenant.TenantContext.supplyAcrossTenants(
        () ->
            consultantRepository
                .findByIdAndDeleteDateIsNull(consultantId)
                .map(de.caritas.cob.userservice.api.model.Consultant::getDisplayName)
                .filter(name -> !name.isBlank())
                .orElse(null));
  }

  /** The pseudonym the person registered with; never the e-mail address. */
  private String displayName(User user) {
    return user.getUsername() == null ? null : USERNAMES.decodeUsername(user.getUsername());
  }

  private CallKnockDTO toKnockDto(GroupChatJoinRequest knock, User person) {
    return new CallKnockDTO()
        .displayName(person == null ? null : displayName(person))
        // The picture the person chose, as in the chat (#2237).
        .avatarId(person == null ? null : person.getAvatarId())
        .id(knock.getId())
        // A call-link guest must never learn the conversation of the call (#1487).
        .sessionId(
            knock.getVia() == GroupChatJoinRequest.Via.CALL_LINK ? null : knock.getSessionId())
        .callShareLinkId(
            knock.getVia() == GroupChatJoinRequest.Via.CALL_LINK ? knock.getInviteLinkId() : null)
        .status(CallKnockStatus.valueOf(knock.getStatus().name()))
        .medium(DirectLinkMedium.valueOf(knock.getMedium()))
        .requestedAt(knock.getRequestedAt().atOffset(ZoneOffset.UTC))
        .decidedAt(
            knock.getDecidedAt() == null ? null : knock.getDecidedAt().atOffset(ZoneOffset.UTC))
        .replyCode(
            knock.getDeclineReply() == null
                ? null
                : CallDeclineReplyCode.valueOf(knock.getDeclineReply().name()))
        .callBackAt(
            knock.getCallBackAt() == null ? null : knock.getCallBackAt().atOffset(ZoneOffset.UTC));
  }

  DirectLinkDTO toDto(AgencyInviteLink link, Map<Long, TopicDTO> topics) {
    return toDto(link, topics, invitations.appointmentOf(link));
  }

  private DirectLinkDTO toDto(
      AgencyInviteLink link,
      Map<Long, TopicDTO> topics,
      Optional<de.caritas.cob.userservice.api.model.SessionAppointment> appointmentOfLink) {
    var medium = InviteLinkChatType.valueOf(link.getChatType());
    var topic = link.getTopicId() == null ? null : topics.get(link.getTopicId());
    var dto = baseDto(link, medium, topic);
    dto.accessMode(
        de.caritas.cob.userservice.api.adapters.web.dto.DirectInvitationAccessMode.valueOf(
            link.effectiveAccessMode().name()));
    dto.guestAccountMode(
        de.caritas.cob.userservice.api.adapters.web.dto.GuestAccountMode.valueOf(
            link.effectiveGuestAccountMode().name()));
    if (medium != InviteLinkChatType.CHAT) {
      dto.knock(link.isKnock());
      // With "Anklopfen" off, people of an invitation with an appointment come in directly.
      if (link.getAppointmentId() != null && !link.isKnock()) {
        dto.admission(DirectLinkDTO.AdmissionEnum.DIRECT);
      }
    }
    appointmentOfLink.ifPresent(
        appointment -> {
          var schedule = DirectInvitationService.scheduleOf(link, appointment);
          dto.appointment(
                  new DirectInvitationAppointmentDTO()
                      .id(appointment.getId())
                      .startTime(appointment.getStartTime().atOffset(ZoneOffset.UTC))
                      .endTime(appointment.getEndTime().atOffset(ZoneOffset.UTC))
                      .status(
                          DirectInvitationAppointmentDTO.StatusEnum.fromValue(
                              appointment.getStatus().name())))
              .validityAfterEndMinutes(schedule.validityAfterEndMinutes())
              .callOpensAt(schedule.callOpensAt().atOffset(ZoneOffset.UTC))
              .sessionId(appointment.getSession() == null ? null : appointment.getSession().getId())
              .joinsExistingSession(link.isJoinsExistingSession());
        });
    if (link.getExpiresAt() != null) {
      dto.expiresAt(link.getExpiresAt().atOffset(ZoneOffset.UTC))
          .expired(
              InviteLinkStatus.EXPIRED.name().equals(link.getStatus())
                  || link.getExpiresAt().isBefore(invitations.now()));
    }
    return dto;
  }

  private DirectLinkDTO baseDto(AgencyInviteLink link, InviteLinkChatType medium, TopicDTO topic) {
    return new DirectLinkDTO()
        .id(link.getId())
        .token(link.getToken())
        .url(entryUrl(link.getToken()))
        .name(link.getName())
        .topicId(link.getTopicId())
        .topicName(topic == null ? null : topic.getName())
        .agencyId(link.getAgencyId())
        .medium(DirectLinkMedium.valueOf(medium.name()))
        .temporary(link.isTemporaryAccount())
        .active(InviteLinkStatus.ACTIVE.name().equals(link.getStatus()))
        .admission(DirectLinkDTO.AdmissionEnum.valueOf(medium.admission().name()))
        .createDate(
            link.getCreateDate() == null ? null : link.getCreateDate().atOffset(ZoneOffset.UTC))
        .scheduledAt(
            link.getScheduledAt() == null ? null : link.getScheduledAt().atOffset(ZoneOffset.UTC));
  }

  private static LocalDateTime startOf(DirectInvitationAppointmentInputDTO appointment) {
    return appointment == null ? null : toUtc(appointment.getStartTime());
  }

  private static LocalDateTime endOf(DirectInvitationAppointmentInputDTO appointment) {
    return appointment == null ? null : toUtc(appointment.getEndTime());
  }

  /** Link times are stored in UTC, like {@code create_date}. */
  private static LocalDateTime toUtc(OffsetDateTime time) {
    return time == null ? null : time.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
  }

  /** Same entry route as the admin invite links: the frontend's /invite/:token. */
  private String entryUrl(String token) {
    var base = appBaseUrl == null ? "" : appBaseUrl.replaceAll("/+$", "");
    return base + "/invite/" + token;
  }
}
