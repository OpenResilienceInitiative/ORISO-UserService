package de.caritas.cob.userservice.api.adapters.web.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** How an advice seeker entered the registration (ADR-040 decision 10). */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class RegistrationEntryDTO {

  @JsonProperty("slug")
  private String slug;

  @JsonProperty("aid")
  private Long aid;
}
