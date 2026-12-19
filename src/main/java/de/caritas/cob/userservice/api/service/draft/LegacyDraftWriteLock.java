package de.caritas.cob.userservice.api.service.draft;

import de.caritas.cob.userservice.api.port.out.TransactionNamedLock;
import lombok.RequiredArgsConstructor;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class LegacyDraftWriteLock {
  private final TransactionNamedLock lock;

  void acquireForCurrentTransaction(String userId) {
    lock.acquire(lockName(userId));
  }

  static String lockName(String userId) {
    // Scopes follow database collation and can have equivalent spellings. Serialize new
    // legacy scopes by authenticated owner, using the same key as older replicas.
    return "oriso:draft:" + DigestUtils.sha256Hex(userId).substring(0, 48);
  }
}
