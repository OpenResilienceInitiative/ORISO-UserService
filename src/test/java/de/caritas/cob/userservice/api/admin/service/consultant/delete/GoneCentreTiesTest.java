package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.DeletionAuditLog;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** ORISO-Frontend#3066: a group of Träger 1 whose centres 7 and 8 are both gone. */
class GoneCentreTiesTest {

  private static final Long CHAT = 3L;
  private static final List<Long> CENTRES = List.of(7L, 8L);

  private final ConsultantRepository consultants = mock(ConsultantRepository.class);
  private final ConsultantAgencyRepository staff = mock(ConsultantAgencyRepository.class);
  private final UserChatRepository adviceSeekers = mock(UserChatRepository.class);
  private final DeletionAuditLogRepository deletionLog = mock(DeletionAuditLogRepository.class);
  private final GoneCentreTies ties =
      new GoneCentreTies(consultants, staff, adviceSeekers, deletionLog);

  @Test
  void nothingTiesIt_When_everyCentreIsOnRecordAsTheOwnTraegers() {
    anAdviceSeekerOfAnotherTraeger();
    onRecord(entry(7L, 1L), entry(7L, 1L), entry(8L, 1L));

    assertThat(tie()).isEqualTo(GoneCentreTies.Tie.NONE);
  }

  @Test
  void oneCentreOnRecordDoesNotSpeakForTheOther() {
    anAdviceSeekerOfAnotherTraeger();
    onRecord(entry(7L, 1L));

    assertThat(tie()).isEqualTo(GoneCentreTies.Tie.UNPROVEN);
  }

  @Test
  void oneCentreOfAnotherTraegerIsEnoughToKeepIt() {
    anAdviceSeekerOfAnotherTraeger();
    onRecord(entry(7L, 1L), entry(8L, 2L));

    assertThat(tie()).isEqualTo(GoneCentreTies.Tie.UNPROVEN);
  }

  @Test
  void contradictingEntriesAboutOneCentreProveNothing() {
    anAdviceSeekerOfAnotherTraeger();
    onRecord(entry(7L, 1L), entry(8L, 1L), entry(8L, 2L));

    assertThat(tie()).isEqualTo(GoneCentreTies.Tie.UNPROVEN);
  }

  @Test
  void anEntryWithoutATraegerSaysNothing() {
    anAdviceSeekerOfAnotherTraeger();
    onRecord(entry(7L, 1L), entry(8L, null));
    assertThat(tie()).isEqualTo(GoneCentreTies.Tie.UNPROVEN);

    onRecord(entry(7L, 1L), entry(8L, null), entry(8L, 1L));
    assertThat(tie()).isEqualTo(GoneCentreTies.Tie.NONE);
  }

  @Test
  void oneAdviceSeekerOfAnotherTraegerAmongTheOwnOnesIsEnough() {
    when(adviceSeekers.findTenantIdsOfAdviceSeekers(CHAT)).thenReturn(Set.of(1L, 2L));

    assertThat(tie()).isEqualTo(GoneCentreTies.Tie.UNPROVEN);
  }

  @Test
  void oneAssignedCounsellorOfAnotherTraegerAmongTheOwnOnesIsEnough() {
    var assigned = List.of(assigned(1L), assigned(2L));
    when(staff.findByAgencyIdInAndDeleteDateIsNull(CENTRES)).thenReturn(assigned);

    assertThat(tie()).isEqualTo(GoneCentreTies.Tie.UNPROVEN);
  }

  private void anAdviceSeekerOfAnotherTraeger() {
    when(adviceSeekers.findTenantIdsOfAdviceSeekers(CHAT)).thenReturn(Set.of(2L));
  }

  private void onRecord(DeletionAuditLog... entries) {
    when(deletionLog.findByTargetTypeAndTargetIdIn(
            DeletionAuditTargetType.AGENCY, List.of("7", "8")))
        .thenReturn(Arrays.asList(entries));
  }

  private static DeletionAuditLog entry(Long centre, Long tenant) {
    return DeletionAuditLog.builder().targetId(String.valueOf(centre)).tenantId(tenant).build();
  }

  private static ConsultantAgency assigned(Long tenant) {
    var consultant = new Consultant();
    consultant.setTenantId(tenant);
    var relation = new ConsultantAgency();
    relation.setConsultant(consultant);
    return relation;
  }

  private GoneCentreTies.Tie tie() {
    var chat = new Chat();
    chat.setId(CHAT);
    var leaving = new Consultant();
    leaving.setTenantId(1L);
    return ties.of(chat, leaving, CENTRES, List.of());
  }
}
