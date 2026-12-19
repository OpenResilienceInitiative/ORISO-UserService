package de.caritas.cob.userservice.api.service.consultant;

import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionInfo;

/**
 * The repair minted a new chat account but could not store it. The account is this consultant's, so
 * the next attempt may adopt it; the unattended backfill uses this to adopt nothing else (US#1779).
 * Answers like every other {@link DistributedTransactionException}.
 */
public class ChatIdentityNotStoredException extends DistributedTransactionException {

  public ChatIdentityNotStoredException(Exception cause, DistributedTransactionInfo info) {
    super(cause, info);
  }
}
