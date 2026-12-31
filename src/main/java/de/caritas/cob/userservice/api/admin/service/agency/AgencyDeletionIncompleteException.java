package de.caritas.cob.userservice.api.admin.service.agency;

/** AgencyService marked the agency, but something that belongs to it could not be handled. */
public class AgencyDeletionIncompleteException extends RuntimeException {

  public AgencyDeletionIncompleteException(Long agencyId) {
    super("Agency " + agencyId + " is marked, but not everything that belongs to it");
  }
}
