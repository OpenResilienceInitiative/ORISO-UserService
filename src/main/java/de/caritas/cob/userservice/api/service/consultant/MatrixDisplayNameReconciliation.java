package de.caritas.cob.userservice.api.service.consultant;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

/**
 * Rewrites Matrix profiles that still carry a counsellor's or admin's real name
 * (ORISO-UserService#1203, finding 3).
 *
 * <p>The Matrix display name is a global profile field: every member of a shared room, the advice
 * seeker included, reads it through {@code /joined_members}. Accounts provisioned before
 * ORISO-UserService#1200, and Support Admin accounts registered by the support handshake before
 * #1203, may still hold first and last name, and nothing renames them until the next identity edit.
 *
 * <p>The reconciliation compares each account's current profile with the name {@link
 * ConsultantDisplayNameResolver} decides and only touches a profile that is the real name and
 * differs from that decision. A profile the counsellor chose as their public display name is left
 * alone, so a second run finds nothing to do. Dry run reports the planned changes and changes
 * nothing. Logs carry counts and application user ids, never a name or a Matrix id.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MatrixDisplayNameReconciliation {

  static final int PAGE_SIZE = 200;

  /** The summary names at most this many user ids; the {@link Report} holds all of them. */
  static final int LOGGED_IDS = 100;

  /**
   * After this many unreadable profiles in a row the homeserver is taken to be down or
   * misconfigured, and the run stops instead of logging every account.
   */
  static final int MAX_CONSECUTIVE_UNREADABLE = 20;

  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull AdminRepository adminRepository;
  private final @NonNull MatrixUserClient matrixUserClient;
  private final @NonNull MatrixConfig matrixConfig;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;

  /** What a run found and did. The ids are application user ids (consultant or admin id). */
  public record Report(
      boolean dryRun,
      int examined,
      List<String> plannedUserIds,
      int changed,
      List<String> failedUserIds,
      int unreadable,
      boolean aborted) {}

  /**
   * @param dryRun {@code true} to only report the profiles that would be rewritten
   * @return the report of this run
   */
  public Report run(boolean dryRun) {
    var run = new Run(dryRun);
    var consultantAccounts = new HashSet<String>();
    // Active counsellors first: a re-created counsellor reactivates the account of a soft-deleted
    // row, and the active row's public display name must decide the name. Each account is
    // reconciled once.
    for (boolean deletedRows : new boolean[] {false, true}) {
      forEachPage(
          run,
          consultantRepository::findAll,
          consultant -> {
            // Soft-deleted counsellors too: their account stays in its rooms until the deletion
            // workflow erases it, and an erased profile reads as no name and is skipped.
            if ((consultant.getDeleteDate() != null) != deletedRows
                || isBlank(consultant.getMatrixUserId())
                || !consultantAccounts.add(consultant.getMatrixUserId())) {
              return;
            }
            run.reconcile(
                consultant.getId(),
                consultant.getMatrixUserId(),
                consultant.getFirstName(),
                consultant.getLastName(),
                consultantDisplayNameResolver.resolveMatrixDisplayName(consultant));
          });
    }
    forEachPage(
        run,
        adminRepository::findAll,
        admin -> {
          var matrixUserId = supportAccountOf(admin);
          // An account a counsellor row points at was handled above, under the counsellor's rule.
          if (matrixUserId == null || consultantAccounts.contains(matrixUserId)) {
            return;
          }
          run.reconcile(
              admin.getId(),
              matrixUserId,
              admin.getFirstName(),
              admin.getLastName(),
              consultantDisplayNameResolver.resolveMatrixDisplayName(null, admin.getUsername()));
        });
    var report = run.report();
    var ids = report.plannedUserIds();
    log.info(
        "Matrix display name reconciliation ({}{}): examined {}, holding a real name {}, changed {},"
            + " failed {}, unreadable {}; user ids{} {}",
        dryRun ? "dry run" : "applied",
        report.aborted() ? ", aborted" : "",
        report.examined(),
        ids.size(),
        report.changed(),
        report.failedUserIds().size(),
        report.unreadable(),
        ids.size() > LOGGED_IDS ? " (first " + LOGGED_IDS + ")" : "",
        ids.subList(0, Math.min(ids.size(), LOGGED_IDS)));
    return report;
  }

  /**
   * Whether a profile display name is the person's real name: first and last name in either order
   * (comma allowed), or the one part that exists when the other is blank. Case and spacing do not
   * matter.
   */
  static boolean isRealName(String displayName, String firstName, String lastName) {
    var current = normalize(displayName);
    if (current.isEmpty()) {
      return false;
    }
    var first = normalize(firstName);
    var last = normalize(lastName);
    if (first.isEmpty() && last.isEmpty()) {
      return false;
    }
    if (first.isEmpty() || last.isEmpty()) {
      return current.equals(first.isEmpty() ? last : first);
    }
    return Set.of(first + " " + last, last + " " + first, last + ", " + first).contains(current);
  }

  private static String normalize(String value) {
    if (value == null) {
      return "";
    }
    return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC)
        .strip()
        .replaceAll("\\s+", " ")
        .replaceAll(" ?, ?", ", ")
        .toLowerCase(Locale.ROOT);
  }

  /** The localpart the support handshake registers for an admin: the admin's username. */
  private String supportAccountOf(Admin admin) {
    if (isBlank(admin.getUsername())) {
      return null;
    }
    return "@" + admin.getUsername().toLowerCase(Locale.ROOT) + ":" + matrixConfig.getServerName();
  }

  /** Every row of every Träger, in a stable order, one page at a time. */
  private static <T> void forEachPage(
      Run run, Function<Pageable, Page<T>> query, java.util.function.Consumer<T> action) {
    Pageable pageable = PageRequest.of(0, PAGE_SIZE, Sort.by("id"));
    while (!run.aborted) {
      final Pageable current = pageable;
      var page = TenantContext.supplyAcrossTenants(() -> query.apply(current));
      for (var row : page.getContent()) {
        if (run.aborted) {
          return;
        }
        action.accept(row);
      }
      if (!page.hasNext()) {
        return;
      }
      pageable = page.nextPageable();
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private final class Run {
    private final boolean dryRun;
    private int examined;
    private final List<String> planned = new ArrayList<>();
    private int changed;
    private final List<String> failed = new ArrayList<>();
    private int unreadable;
    private int consecutiveUnreadable;
    private boolean aborted;

    private Run(boolean dryRun) {
      this.dryRun = dryRun;
    }

    void reconcile(
        String userId, String matrixUserId, String firstName, String lastName, String target) {
      examined++;
      String current;
      try {
        current = matrixUserClient.readDisplayName(matrixUserId);
      } catch (RuntimeException unreadableProfile) {
        unreadable++;
        log.warn(
            "Could not read the Matrix profile of user {} ({}); skipped",
            userId,
            // The client's own failures name only the cause; any other message may quote the
            // request path, which carries the Matrix id.
            unreadableProfile instanceof IllegalStateException
                ? unreadableProfile.getMessage()
                : unreadableProfile.getClass().getSimpleName());
        if (++consecutiveUnreadable >= MAX_CONSECUTIVE_UNREADABLE) {
          aborted = true;
          log.warn(
              "Matrix display name reconciliation stops: {} profiles in a row could not be read",
              consecutiveUnreadable);
        }
        return;
      }
      consecutiveUnreadable = 0;
      if (current == null
          || isBlank(target)
          || Objects.equals(current, target)
          || !isRealName(current, firstName, lastName)) {
        return;
      }
      planned.add(userId);
      if (dryRun) {
        return;
      }
      boolean updated;
      try {
        updated = matrixUserClient.updateUserDisplayName(matrixUserId, target);
      } catch (RuntimeException e) {
        updated = false;
      }
      if (updated) {
        changed++;
      } else {
        failed.add(userId);
        log.warn("Matrix refused the display name of user {}; it stays as it was", userId);
      }
    }

    Report report() {
      return new Report(
          dryRun,
          examined,
          List.copyOf(planned),
          changed,
          List.copyOf(failed),
          unreadable,
          aborted);
    }
  }
}
