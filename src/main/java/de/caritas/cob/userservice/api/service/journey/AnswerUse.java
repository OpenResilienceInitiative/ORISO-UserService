package de.caritas.cob.userservice.api.service.journey;

import java.util.Map;

/**
 * What an answer is used for (ADR-040 decision 5): for the counsellor, for the statistics, both or
 * neither (then only for conditions and matching). A missing use reads as counsellor only.
 */
public record AnswerUse(boolean counsellor, boolean statistics) {

  public static final AnswerUse DEFAULT = new AnswerUse(true, false);

  public static AnswerUse of(Object holder) {
    if (!(holder instanceof Map<?, ?> map) || !(map.get("use") instanceof Map<?, ?> use)) {
      return DEFAULT;
    }
    return new AnswerUse(
        !Boolean.FALSE.equals(use.get("counsellor")), Boolean.TRUE.equals(use.get("statistics")));
  }

  public boolean stored() {
    return counsellor || statistics;
  }
}
