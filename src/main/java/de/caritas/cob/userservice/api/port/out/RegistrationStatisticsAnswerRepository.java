package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.RegistrationStatisticsAnswer;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RegistrationStatisticsAnswerRepository
    extends JpaRepository<RegistrationStatisticsAnswer, Long> {}
