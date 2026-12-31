package de.caritas.cob.userservice.api.adapters.web.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import lombok.ToString;

@Data
public class MagicLinkConsumeDTO {

  @ToString.Exclude @NotBlank private String token;
}
