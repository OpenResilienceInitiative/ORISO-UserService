package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.RegistrationAnswers;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RegistrationAnswersRepository extends JpaRepository<RegistrationAnswers, Long> {}
