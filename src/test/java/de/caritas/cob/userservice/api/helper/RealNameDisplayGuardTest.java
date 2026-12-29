package de.caritas.cob.userservice.api.helper;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * ORISO-UserService#1203 source guard: a counsellor's or admin's real name is assembled only where
 * it is meant to be read.
 *
 * <p>Five places independently wrote {@code displayName ?? getFullName() ?? username} on a path an
 * advice seeker or Matrix could read (CaseHandoverService, EventNotificationService,
 * SessionSupervisorController, GroupChatMembershipService, ChatService). Each looked locally
 * sensible. {@link ConsultantDisplayNameResolver} is the one place that decides which name may be
 * shown; this test makes the wrong shape fail the build instead of a review.
 *
 * <p>ArchUnit is not a dependency of this module, so the guard scans {@code src/main/java} the way
 * {@code NoHardcodedMatrixServerIpTest} does. It flags, outside comments, every {@code
 * .getFullName()} call and every concatenation of first and last name. A file may contain one only
 * when it is listed in {@link #ALLOWED} with the reason it is not a Matrix or advice-seeker path.
 * An entry that no longer matches fails too, so the list cannot rot into a blanket exception.
 */
class RealNameDisplayGuardTest {

  private static final Path SOURCE_ROOT = Path.of("src/main/java/de/caritas/cob/userservice/api");

  /** Matched against one statement at a time, whitespace collapsed, comments removed. */
  private static final List<Pattern> REAL_NAME_SHAPES =
      List.of(
          Pattern.compile("\\.getFullName\\(\\)"),
          Pattern.compile("getFirstName\\(\\) ?\\+"),
          Pattern.compile("getLastName\\(\\) ?\\+"),
          Pattern.compile("\\+ ?[\\w.()]*getLastName\\(\\)"),
          // Stream.of(...), String.join(...), String.format(...), "...".formatted(...) and the
          // like.
          Pattern.compile(
              "(?:Stream\\.of|\\.join|format|formatted)\\([^;]*getFirstName\\(\\)[^;]*getLastName\\(\\)"));

  /** String literals go first, so a "/*" or "//" inside one does not read as a comment. */
  private static final Pattern STRING_LITERAL = Pattern.compile("\"(?:\\\\.|[^\"\\\\\n])*\"");

  private static final Pattern CHAR_LITERAL = Pattern.compile("'(?:\\\\.|[^'\\\\])'");

  private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
  private static final Pattern LINE_COMMENT = Pattern.compile("//[^\\n]*");

  /**
   * Files allowed to assemble a real name, relative to {@link #SOURCE_ROOT}, each with the reason.
   * Read the use before adding one: "it only shows it to colleagues" is a reason, "it is an
   * existing fallback" is not.
   */
  private static final Map<String, String> ALLOWED =
      Map.ofEntries(
          // E-mail to the person themselves (salutation).
          Map.entry(
              "service/emailsupplier/NewEnquiryEmailSupplier.java",
              "salutation of the mail sent to the counsellor themselves"),
          Map.entry(
              "service/emailsupplier/NewDirectEnquiryEmailSupplier.java",
              "salutation of the mail sent to the counsellor themselves"),
          Map.entry(
              "workflow/enquirynotification/service/EnquiryNotificationService.java",
              "salutation of the digest mail sent to the counsellor themselves"),
          // Staff-only e-mail.
          Map.entry(
              "service/emailsupplier/AssignEnquiryEmailSupplier.java",
              "mail to the receiving counsellor naming them and the assigning colleague"),
          // Admin paths and identity records.
          Map.entry(
              "service/absence/AbsenceYearlyCheck.java",
              "yearly mail to administrators listing absent counsellors"),
          Map.entry(
              "service/accountinvite/onboarding/TenantAdminOnboardingService.java",
              "the tenant admin's DPA signature record (identity, not display)"),
          Map.entry(
              "admin/service/admin/AdminResponseDTOBuilder.java",
              "admin management API response about the admin account"),
          Map.entry(
              "service/accountinvite/InviteBoard.java",
              "the admin's own list of the invitations they sent"),
          Map.entry(
              "service/contactperson/ContactPersonResolver.java",
              "an admin named as contact person to the counsellors of their centre"),
          Map.entry(
              "service/deletionsettings/DeletionSettingsService.java",
              "the admin who changed a deletion setting, in the configuration change log that"
                  + " only admins read (/useradmin/configuration-changes, ADR-049)"),
          // Colleague-only surfaces: internal display name, else the real name (#996 legacy).
          // No advice seeker reaches them; they are not Matrix profile fields.
          Map.entry(
              "adapters/web/controller/UserConsultantControllerDelegate.java",
              "the tenant's team list for counsellors, which carries first and last name anyway"),
          Map.entry(
              "service/AgencyAdminContactService.java",
              "agency admin contacts, answered to counsellors of that centre only"),
          Map.entry(
              "service/calendar/CalendarColleagueScope.java",
              "colleague calendar list (ADR-032), counsellors only"),
          Map.entry(
              "helper/ColleagueChatDisplayName.java",
              "names inside an internal group chat of colleagues, behind isColleagueOnly; every"
                  + " chat an advice seeker can be in uses ConsultantDisplayNameResolver"),
          Map.entry(
              "service/CaseHandoverService.java",
              "colleague picker of a case handover, counsellors only"),
          Map.entry(
              "facade/InternalSubsetChatFacade.java",
              "default topic and candidate list of a counsellors-only internal chat"));

  @Test
  void noDisplayPathAssemblesARealNameOutsideTheAllowList() throws IOException {
    assertThat(Files.isDirectory(SOURCE_ROOT))
        .as("expected %s relative to module root %s", SOURCE_ROOT, Path.of("").toAbsolutePath())
        .isTrue();

    var violations = new ArrayList<String>();
    var filesWithRealName = new TreeSet<String>();
    try (Stream<Path> paths = Files.walk(SOURCE_ROOT)) {
      paths
          .filter(Files::isRegularFile)
          .filter(path -> path.toString().endsWith(".java"))
          .forEach(path -> scan(path, violations, filesWithRealName));
    }

    assertThat(violations)
        .as(
            "A real name is assembled on a path that is not on the allow-list. Use"
                + " ConsultantDisplayNameResolver for anything Matrix or an advice seeker can"
                + " read; add an entry to ALLOWED only with the reason it is neither")
        .isEmpty();

    Set<String> stale = new TreeSet<>(ALLOWED.keySet());
    stale.removeAll(filesWithRealName);
    assertThat(stale).as("allow-list entries that no longer assemble a real name").isEmpty();
  }

  private static void scan(Path path, List<String> violations, Set<String> filesWithRealName) {
    var relative = SOURCE_ROOT.relativize(path).toString().replace('\\', '/');
    String source;
    try {
      source = Files.readString(path, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    var withoutChars = CHAR_LITERAL.matcher(source).replaceAll("' '");
    var withoutStrings = STRING_LITERAL.matcher(withoutChars).replaceAll("\"\"");
    var code =
        LINE_COMMENT.matcher(BLOCK_COMMENT.matcher(withoutStrings).replaceAll(" ")).replaceAll("");
    // Statement by statement, so a concatenation split over several lines is still one match.
    for (var statement : code.split("[;{}]")) {
      var normalized = statement.replaceAll("\\s+", " ").strip();
      if (REAL_NAME_SHAPES.stream().noneMatch(shape -> shape.matcher(normalized).find())) {
        continue;
      }
      filesWithRealName.add(relative);
      if (!ALLOWED.containsKey(relative)) {
        violations.add(relative + ": " + normalized);
      }
    }
  }
}
