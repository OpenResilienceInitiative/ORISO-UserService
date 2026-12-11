package de.caritas.cob.userservice.api.service.adminlogs;

/** API descriptions of the shared admin log filters (ORISO-Admin#1368). */
public final class AdminLogParams {

  public static final String FROM =
      "Von: ISO date (whole day in Europe/Berlin, inclusive) or ISO instant with offset"
          + " (inclusive)";
  public static final String TO =
      "Bis: ISO date (whole day in Europe/Berlin, inclusive) or ISO instant with offset"
          + " (inclusive to the second)";
  public static final String TENANT =
      "Träger id; only narrows the caller's reach, a foreign Träger answers an empty page";
  public static final String AGENCY =
      "Beratungsstelle id; only narrows the caller's reach, a foreign one answers an empty page";

  private AdminLogParams() {}
}
