package de.caritas.cob.userservice.api.facade.userdata;

import static org.apache.commons.lang3.BooleanUtils.isTrue;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.adapters.web.dto.AbsenceDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.helper.Helper;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantPublicName;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class ConsultantDataFacade {

  private final @NonNull ConsultantService consultantService;
  private final @NonNull AccountManaging accountManager;
  private final @NonNull UserDtoMapper userDtoMapper;
  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;
  private final @NonNull AbsenceAppointmentCancellation absenceAppointmentCancellation;

  /**
   * Updates a {@link Consultant} with the absence data from a (@Link AbsenceDTO).
   *
   * @param absence {@link AbsenceDTO}
   */
  public Consultant updateConsultantAbsent(Consultant consultant, AbsenceDTO absence) {
    var switchedOn = isTrue(absence.getAbsent());
    var start = switchedOn ? absence.getStart() : null;
    var end = switchedOn ? absence.getEnd() : null;
    if (start != null && end != null && end.isBefore(start)) {
      throw new BadRequestException("The absence must not end before it starts.");
    }
    consultant.setAbsent(switchedOn);
    // ORISO-Frontend#2303: switching off ends the absence together with its planned range.
    consultant.setAbsenceStart(start);
    consultant.setAbsenceEnd(end);

    if (isNotBlank(absence.getMessage())) {
      consultant.setAbsenceMessage(Helper.removeHTMLFromText(absence.getMessage()));
    } else {
      consultant.setAbsenceMessage(null);
    }
    var saved = this.consultantService.saveConsultant(consultant);
    if (switchedOn) {
      cancelAppointmentsInAbsence(saved);
    }
    return saved;
  }

  /**
   * ORISO-Frontend#2500: the absence is stored even if a cancellation fails; the hourly sweep
   * cancels what is left of the current week.
   */
  private void cancelAppointmentsInAbsence(Consultant consultant) {
    try {
      absenceAppointmentCancellation.onAbsenceSaved(consultant);
    } catch (RuntimeException failure) {
      log.warn(
          "Cancelling the appointments of an absence failed; the sweep retries ({})",
          failure.getClass().getSimpleName());
    }
  }

  public void addConsultantDisplayNameToSessionList(GroupSessionListResponseDTO response) {
    if (response == null || response.getSessions() == null) {
      return;
    }
    try {
      membersOnlyChatAccess.readByChatScope(
          response.getSessions(),
          row -> row.getChat() == null ? null : row.getChat().getId(),
          this::addGroupNames);
    } catch (RuntimeException failure) {
      // If the scope could not be established, never retry outside the tenant.
      log.warn("Room list returned without owner names ({})", failure.getClass().getSimpleName());
    }
  }

  private void addGroupNames(List<GroupSessionResponseDTO> rows) {
    addNames(
        rows.stream().map(GroupSessionResponseDTO::getConsultant).filter(Objects::nonNull).toList(),
        GroupSessionConsultantDTO::getId,
        GroupSessionConsultantDTO::getUsername,
        (owner, name) -> {
          // FE#2494: a team session may carry just the counsellor id.
          if (owner.getUsername() == null) {
            owner.setUsername(name.username());
          }
          owner.setDisplayName(name.displayName());
        });
  }

  public void addConsultantDisplayNameToSessionList(UserSessionListResponseDTO response) {
    if (response == null || response.getSessions() == null) {
      return;
    }
    addNames(
        response.getSessions().stream()
            .map(UserSessionResponseDTO::getConsultant)
            .filter(Objects::nonNull)
            .toList(),
        SessionConsultantForUserDTO::getConsultantId,
        SessionConsultantForUserDTO::getUsername,
        (owner, name) -> owner.setDisplayName(name.displayName()));
  }

  public void addConsultantDisplayNameToSessionList(List<ConsultantSessionResponseDTO> sessions) {
    addNames(
        sessions.stream()
            .map(ConsultantSessionResponseDTO::getConsultant)
            .filter(Objects::nonNull)
            .toList(),
        SessionConsultantForConsultantDTO::getId,
        SessionConsultantForConsultantDTO::getUsername,
        (owner, name) -> owner.setDisplayName(name.displayName()));
  }

  /**
   * One response and one access scope. Never retry a missing or deleted ID under a reused login.
   */
  private <T> void addNames(
      List<T> owners,
      Function<T, String> idOf,
      Function<T, String> usernameOf,
      BiConsumer<T, ConsultantPublicName> apply) {
    var ids = owners.stream().map(idOf).filter(Objects::nonNull).distinct().toList();
    var names = publicNames(ids);
    var legacy = new HashMap<String, Optional<ConsultantPublicName>>();
    for (var owner : owners) {
      var id = idOf.apply(owner);
      if (id != null) {
        var name = names.get(id);
        if (name != null) {
          apply.accept(owner, name);
        }
      } else {
        var username = usernameOf.apply(owner);
        if (username != null) {
          legacy
              .computeIfAbsent(username, this::legacyName)
              .ifPresent(name -> apply.accept(owner, name));
        }
      }
    }
  }

  private Map<String, ConsultantPublicName> publicNames(List<String> ids) {
    try {
      return ids.isEmpty() ? Map.of() : consultantService.publicNames(ids);
    } catch (RuntimeException failure) {
      log.warn(
          "Session list returned without owner names ({})", failure.getClass().getSimpleName());
      return Map.of();
    }
  }

  private Optional<ConsultantPublicName> legacyName(String username) {
    try {
      return accountManager
          .findConsultantByUsername(username)
          .map(userDtoMapper::displayNameOf)
          .map(displayName -> new ConsultantPublicName(null, username, displayName));
    } catch (RuntimeException failure) {
      log.warn("Could not resolve a consultant name ({})", failure.getClass().getSimpleName());
      return Optional.empty();
    }
  }
}
