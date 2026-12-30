package de.caritas.cob.userservice.api.adapters.web.dto;

import java.util.List;

/**
 * The users of one tenant that match an add-on's audience query (contract oriso-addon/v1, ADR-034):
 * ids only, no name, e-mail address or counselling data.
 *
 * @param total number of all matching users, not only of this page
 * @param next pass it as {@code after} for the next page; null on the last one
 */
public record AddonAudienceDTO(long total, List<String> userIds, String next) {}
