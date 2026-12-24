package de.caritas.cob.userservice.api.service;

import static de.caritas.cob.userservice.api.helper.BatchLookup.inBatches;
import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantMobileToken;
import de.caritas.cob.userservice.api.model.ConsultantPublicName;
import de.caritas.cob.userservice.api.port.out.ConsultantMobileTokenRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ConsultantService {

  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull ConsultantMobileTokenRepository consultantMobileTokenRepository;

  /** Same public name as the account mapper. The tenant filter applies to the consultant root. */
  public Map<String, ConsultantPublicName> publicNames(List<String> ids) {
    var transcoder = new UsernameTranscoder();
    var names = new HashMap<String, ConsultantPublicName>();
    inBatches(ids.stream(), consultantRepository::findPublicNamesByIdInAndDeleteDateIsNull)
        .forEach(
            row -> {
              var displayName =
                  row.displayName() == null ? null : transcoder.decodeUsername(row.displayName());
              names.put(row.id(), new ConsultantPublicName(row.id(), row.username(), displayName));
            });
    return names;
  }

  /**
   * Save a {@link Consultant} to the database.
   *
   * @param consultant {@link Consultant}
   * @return the {@link Consultant}
   */
  public Consultant saveConsultant(Consultant consultant) {
    return consultantRepository.save(consultant);
  }

  /**
   * Clears the "must change password" flag after a reset, whatever the request's tenant (#1699).
   */
  public void clearPasswordChangeRequirement(String consultantId) {
    consultantRepository.clearPasswordChangeRequired(consultantId, nowInUtc());
  }

  /**
   * Load a {@link Consultant}.
   *
   * @param consultantId consultant ID
   * @return An {@link Optional} with the {@link Consultant} if found
   */
  /**
   * Whether a counsellor marked for deletion still holds the given encoded username, or a chat
   * account of that name: the chat server ignores upper and lower case. Usernames are unique across
   * all tenants, so the lookup ignores the tenant filter.
   */
  public boolean isUsernameHeldByDeletedConsultant(String encodedUsername) {
    return de.caritas.cob.userservice.api.tenant.TenantContext.supplyAcrossTenants(
        () ->
            consultantRepository.existsByUsernameAndDeleteDateIsNotNull(encodedUsername)
                || consultantRepository.isMatrixNameHeldByDeletedConsultant(
                    new UsernameTranscoder().decodeUsername(encodedUsername)));
  }

  public Optional<Consultant> getConsultant(String consultantId) {
    return consultantRepository.findByIdAndDeleteDateIsNull(consultantId);
  }

  public Optional<Consultant> getConsultantByPublicSlug(String publicSlug) {
    return consultantRepository.findByPublicSlugAndDeleteDateIsNull(publicSlug);
  }

  /**
   * Find a {@link Consultant} by ID regardless of soft-delete state (includes deleted records).
   * Used to distinguish "not found" from "found but flagged for deletion".
   *
   * @param consultantId consultant ID
   * @return An {@link Optional} with the {@link Consultant} if it exists in the DB at all
   */
  public Optional<Consultant> findConsultantIncludingDeleted(String consultantId) {
    return consultantRepository.findById(consultantId);
  }

  public Optional<Consultant> getConsultantByMatrixUserId(String matrixUserId) {
    return consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(matrixUserId);
  }

  /**
   * Returns a {@link Consultant} by the provided email address.
   *
   * @param email email address
   * @return An {@link Optional} with the {@link Consultant}
   */
  public Optional<Consultant> findConsultantByEmail(String email) {
    return consultantRepository.findByEmailAndDeleteDateIsNull(email);
  }

  /**
   * Returns a {@link Consultant} by the provided username.
   *
   * @param username username
   * @return An {@link Optional} with the {@link Consultant}
   */
  public Optional<Consultant> getConsultantByUsername(String username) {
    return consultantRepository.findByUsernameAndDeleteDateIsNull(username);
  }

  /**
   * Find a consultant by these steps: 1. username 2. encoded username 3. email.
   *
   * @param username username
   * @param email email address
   * @return an optional with the consultant found or an empty optional
   */
  /**
   * Public sign-in lookups (magic link, password reset) run across every Träger: usernames are
   * unique there, an e-mail counts only if exactly one account carries it.
   */
  public Optional<Consultant> findConsultantForSignIn(String usernameOrEmail) {
    var usernameTranscoder = new UsernameTranscoder();
    return getConsultantByUsername(usernameTranscoder.decodeUsername(usernameOrEmail))
        .or(() -> getConsultantByUsername(usernameTranscoder.encodeUsername(usernameOrEmail)))
        .or(() -> onlyOne(consultantRepository.findAllByEmailAndDeleteDateIsNull(usernameOrEmail)));
  }

  private static <T> Optional<T> onlyOne(List<T> matches) {
    return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
  }

  public Optional<Consultant> findConsultantByUsernameOrEmail(String username, String email) {

    // Search for decoded username
    var usernameTranscoder = new UsernameTranscoder();
    Optional<Consultant> consultantOptional =
        getConsultantByUsername(usernameTranscoder.decodeUsername(username));
    if (consultantOptional.isPresent()) {
      return consultantOptional;
    }

    // Search for encoded username
    consultantOptional = getConsultantByUsername(usernameTranscoder.encodeUsername(username));
    if (consultantOptional.isPresent()) {
      return consultantOptional;
    }

    consultantOptional = findConsultantByEmail(email);
    return consultantOptional;
  }

  /**
   * Find a consultant via the {@link AuthenticatedUser}.
   *
   * @param authenticatedUser {@link AuthenticatedUser}
   * @return {@link Optional} of {@link Consultant}
   */
  public Optional<Consultant> getConsultantViaAuthenticatedUser(
      AuthenticatedUser authenticatedUser) {
    return getConsultant(authenticatedUser.getUserId());
  }

  /**
   * Find all consultants of given agency ID.
   *
   * @param agencyId agency ID
   * @return {@link List} of {@link Consultant}
   */
  public List<Consultant> findConsultantsByAgencyId(Long agencyId) {
    return consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(agencyId);
  }

  public List<Consultant> findActiveConsultantsForTenant(Long tenantId) {
    return consultantRepository.findByTenantIdAndDeleteDateIsNullOrderByFirstNameAscLastNameAsc(
        tenantId);
  }

  /**
   * Adds a mobile client token of the current authenticated consultant in database.
   *
   * @param consultantId the id of the consultant
   * @param mobileToken the new mobile device identifier token
   */
  public void addMobileAppToken(String consultantId, String mobileToken) {
    if (isNotBlank(mobileToken)) {
      this.getConsultant(consultantId)
          .ifPresent(consultant -> this.addConsultantToken(consultant, mobileToken));
    }
  }

  public long getNumberOfActiveConsultants() {
    return consultantRepository.countByDeleteDateIsNull();
  }

  public long getNumberOfActiveConsultants(Long tenantId) {
    return consultantRepository.countByTenantIdAndDeleteDateIsNull(tenantId);
  }

  private void addConsultantToken(Consultant consultant, String mobileToken) {
    verifyTokenDoesNotAlreadyExist(mobileToken);
    var consultantMobileToken = new ConsultantMobileToken();
    consultantMobileToken.setConsultant(consultant);
    consultantMobileToken.setMobileAppToken(mobileToken);
    this.consultantMobileTokenRepository.save(consultantMobileToken);
    consultant.getConsultantMobileTokens().add(consultantMobileToken);
    this.saveConsultant(consultant);
  }

  private void verifyTokenDoesNotAlreadyExist(String mobileToken) {
    if (this.consultantMobileTokenRepository.findByMobileAppToken(mobileToken).isPresent()) {
      throw new ConflictException("Mobile Token already exists");
    }
  }
}
