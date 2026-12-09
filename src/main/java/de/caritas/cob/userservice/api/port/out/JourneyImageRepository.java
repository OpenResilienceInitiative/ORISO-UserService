package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.JourneyImage;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JourneyImageRepository extends JpaRepository<JourneyImage, String> {}
