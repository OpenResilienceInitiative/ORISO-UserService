package de.caritas.cob.userservice.api.model;

/** How a client participates in a Case Handover access decision. */
public enum CaseHandoverConsentMode {
  OPT_IN,
  OPT_OUT,
  /** Inform the advice seeker without asking for a decision. */
  NONE,
  /** No client notification or decision. A standing ask preference still takes precedence. */
  SILENT
}
