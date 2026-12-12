package de.caritas.cob.userservice.api.adapters.web.dto;

import java.util.List;
import java.util.Map;

public record AddonNotificationRequestDTO(
    String userId,
    Long tenantId,
    String addon,
    String appId,
    String slot,
    Long sessionId,
    Boolean important,
    Map<String, String> title,
    Map<String, String> text,
    List<Action> actions) {

  public AddonNotificationRequestDTO(
      String userId,
      Long tenantId,
      String addon,
      String appId,
      String slot,
      Long sessionId,
      Boolean important,
      Map<String, String> title,
      Map<String, String> text) {
    this(userId, tenantId, addon, appId, slot, sessionId, important, title, text, null);
  }

  public record Action(Map<String, String> label, Target target) {}

  public record Target(String appId, String slot, Map<String, String> params) {}
}
