package de.caritas.cob.userservice.api.service.matrix;

import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class MatrixCallBindingWriter {
  private final MatrixCallBindingRepository bindings;
  private final ChatRepository chats;

  /**
   * A uniqueness race must not mark the caller's transaction rollback-only.
   *
   * @return false when the group chat was deleted meanwhile
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean insert(MatrixCallBinding binding) {
    return insertWhileUndeleted(binding);
  }

  /**
   * In the caller's transaction. The foreign key makes the insert wait for the chat's row anyway;
   * taking that lock first also shows a deletion that committed while Matrix was asked. Nothing is
   * locked after it but the new row, so the order (binding, then chat) of a stop stays.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean insertWhileUndeleted(MatrixCallBinding binding) {
    if (binding.getChatId() != null && chats.lockUndeleted(binding.getChatId()).isEmpty()) {
      return false;
    }
    bindings.saveAndFlush(binding);
    return true;
  }
}
