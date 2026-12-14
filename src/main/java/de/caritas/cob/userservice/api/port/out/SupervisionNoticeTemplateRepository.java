package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.SupervisionNoticeTemplate;
import org.springframework.data.repository.CrudRepository;

/** FE#1315: stored wording of the supervision notice, keyed by language code. */
public interface SupervisionNoticeTemplateRepository
    extends CrudRepository<SupervisionNoticeTemplate, String> {}
