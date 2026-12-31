package de.caritas.cob.userservice.api.service.notification;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.DpaSignedNotice;
import de.caritas.cob.userservice.api.model.DpaSignedNotice.AdminHeldReason;
import de.caritas.cob.userservice.api.model.DpaSignedNotice.NoticeRole;
import de.caritas.cob.userservice.api.port.out.DpaSignedNoticeRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * What the platform admin sees of the confirmation mail a Träger's administrator gets once the
 * forwarded contract is signed, and the way to send a held one (ORISO-Admin#1624). A Träger whose
 * administrator signs directly never has such a mail, so it has no entry here.
 */
@Service
@RequiredArgsConstructor
public class DpaConfirmationDesk {

  private static final int MAX_TENANTS = 100;
  private static final int MAX_EMAIL_LENGTH = 255;

  private final @NonNull DpaSignedNoticeRepository noticeRepository;
  private final @NonNull DpaSignedNoticeService noticeService;
  private final @NonNull UserHelper userHelper;
  private final @NonNull Clock clock;

  public enum State {
    SENT,
    /** Being sent, or waiting for its next automatic attempt. */
    PENDING,
    HELD_ADDRESS_CHANGED,
    HELD_DELIVERY_UNCLEAR
  }

  public record Confirmation(
      Long id, Long tenantId, State state, String recipientEmail, LocalDateTime sentAt) {}

  /** The newest confirmation of each Träger; a Träger without one is left out. */
  public List<Confirmation> latestOf(Collection<Long> tenantIds) {
    if (tenantIds.size() > MAX_TENANTS) {
      throw new BadRequestException("At most " + MAX_TENANTS + " tenant ids");
    }
    if (tenantIds.isEmpty()) {
      return List.of();
    }
    Map<Long, DpaSignedNotice> latest = new LinkedHashMap<>();
    noticeRepository
        .findByNoticeRoleAndTenantIdInOrderByIdDesc(NoticeRole.ADMIN, tenantIds)
        .forEach(notice -> latest.putIfAbsent(notice.getTenantId(), notice));
    return latest.values().stream().map(this::toConfirmation).toList();
  }

  /**
   * @param newRecipientEmail the corrected address, or blank for the recorded one
   */
  public Confirmation send(long id, String newRecipientEmail) {
    var notice = require(id);
    var state = stateOf(notice);
    if (state != State.HELD_ADDRESS_CHANGED && state != State.HELD_DELIVERY_UNCLEAR) {
      throw new ConflictException("The confirmation is not held");
    }
    var recipient =
        isBlank(newRecipientEmail) ? notice.getRecipientEmail() : newRecipientEmail.trim();
    if (recipient.length() > MAX_EMAIL_LENGTH || !userHelper.isValidEmail(recipient)) {
      throw new BadRequestException("Invalid recipientEmail");
    }
    noticeService.sendHeldAdminNotice(notice, recipient);
    return toConfirmation(require(id));
  }

  private DpaSignedNotice require(long id) {
    return noticeRepository
        .findById(id)
        .filter(notice -> notice.getNoticeRole() == NoticeRole.ADMIN)
        .orElseThrow(() -> new NotFoundException("Unknown DPA confirmation %s", id));
  }

  private Confirmation toConfirmation(DpaSignedNotice notice) {
    return new Confirmation(
        notice.getId(),
        notice.getTenantId(),
        stateOf(notice),
        notice.getRecipientEmail(),
        notice.getSentAt());
  }

  private State stateOf(DpaSignedNotice notice) {
    if (notice.getSentAt() != null) {
      return State.SENT;
    }
    if (notice.getAdminNextAttemptAt() != null || handoffRunning(notice)) {
      return State.PENDING;
    }
    return notice.getAdminHeldReason() == AdminHeldReason.RECIPIENT_CHANGED
        ? State.HELD_ADDRESS_CHANGED
        : State.HELD_DELIVERY_UNCLEAR;
  }

  private boolean handoffRunning(DpaSignedNotice notice) {
    return notice.getAdminHandoffAt() != null
        && notice
            .getAdminHandoffAt()
            .isAfter(
                LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)
                    .minus(DpaSignedNoticeService.ADMIN_HANDOFF_WINDOW));
  }
}
