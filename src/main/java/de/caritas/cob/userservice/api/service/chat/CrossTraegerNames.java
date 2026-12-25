package de.caritas.cob.userservice.api.service.chat;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.tenant.OwnAskerFilterParameterResolver;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantFilterParameterResolver;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Whether a response may carry a counsellor's real first and last name and username. They follow
 * the display name (Frank's decision of 21 Dec 2026, after #1960): a counsellor of another Träger
 * is named only in a members-only chat ({@link MembersOnlyChatAccess}); inside the caller's Träger
 * nothing changes. The advice seeker they counsel reads the display name alone ({@link
 * #namedToOwnerAtAnotherTraeger}).
 *
 * <p>The counsellor of a chat or session is reached through an association, which the tenant filter
 * does not narrow. So the filter's condition is applied here in memory, to the row already loaded:
 * nothing is read across Träger for it.
 */
@Component
@RequiredArgsConstructor
public class CrossTraegerNames {

  private final TenantFilterParameterResolver tenantFilter;
  private final MembersOnlyChatAccess membersOnly;
  private final OwnAskerFilterParameterResolver ownAsker;

  /**
   * Whether the tenant filter would show the counsellor to the caller right now: the in-memory twin
   * of {@code TenantFilter.CONDITION}, so it agrees with the tenant-scoped display name lookup.
   */
  public boolean inCallerScope(Consultant counsellor) {
    return counsellor != null && inCallerScope(counsellor.getTenantId());
  }

  /** Same for a counsellor read as a projection, by the Träger the counsellor works for. */
  public boolean inCallerScope(Long counsellorTenantId) {
    var scope = tenantFilter.get();
    return TenantContext.TECHNICAL_TENANT_ID.equals(scope)
        || Objects.equals(scope, counsellorTenantId);
  }

  /**
   * ORISO-Frontend#3066: whether the acting advice seeker, a live-chat guest included, reads the
   * display name of the counsellor of their own conversation at another Träger. Never the username:
   * a login can hold a name or mail address. A counsellor from outside the conversation's Träger
   * stays unnamed. False for everybody but the owner.
   */
  public boolean namedToOwnerAtAnotherTraeger(Session session) {
    var counsellor = session.getConsultant();
    return counsellor != null
        && !inCallerScope(counsellor)
        && counsellor.getTenantId() != null
        && counsellor.getTenantId().equals(session.getTenantId())
        && session.getUser() != null
        && ownAsker.get().equals(session.getUser().getUserId());
  }

  /** Whether a response about this chat may name the counsellor. */
  public boolean shownIn(Chat chat, Consultant counsellor) {
    return membersOnly.concerns(chat) || inCallerScope(counsellor);
  }

  /**
   * Whether a response about each of these sessions may name its counsellor. The technical session
   * of a members-only chat names its counsellor across Träger. That is looked up once, and only
   * when a counsellor is outside the caller's scope, so a list of one Träger costs nothing extra.
   */
  public Predicate<Session> shownFor(Collection<? extends Session> sessions) {
    var outside =
        sessions == null
            ? List.<Session>of()
            : sessions.stream()
                .filter(Objects::nonNull)
                .filter(session -> session.getConsultant() != null)
                .filter(session -> !inCallerScope(session.getConsultant()))
                .toList();
    if (outside.isEmpty()) {
      return session -> session != null && inCallerScope(session.getConsultant());
    }
    var membersOnlySessions = membersOnly.membersOnlySessionIds(outside);
    return session ->
        session != null
            && (inCallerScope(session.getConsultant())
                || session.getId() != null && membersOnlySessions.contains(session.getId()));
  }
}
