package de.caritas.cob.userservice.api.port.out;

/** Both numbers come from the caller's tenant. Only the anonymous queue is read across tenants. */
public record RegisteredEnquiryCounts(long total, long alsoInQueue) {

  /** An enquiry can leave the queue between the two independent reads. */
  public long uniqueWith(long anonymous) {
    return total + Math.max(0, anonymous - alsoInQueue);
  }
}
