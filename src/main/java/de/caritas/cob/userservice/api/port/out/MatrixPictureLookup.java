package de.caritas.cob.userservice.api.port.out;

import java.time.Instant;
import java.util.Optional;

/**
 * Outbound question to the chat server: who sent a message, and who uploaded a file. Both stay
 * readable for encrypted messages. An empty answer means "not known", for whatever reason.
 */
public interface MatrixPictureLookup {

  /** A chat message, encrypted or not; anything else in a room is no answer. */
  Optional<SentMessage> findMessage(String eventId);

  /**
   * @param contentUri {@code mxc://<server>/<id>} of a file on our own chat server
   * @return the full Matrix user id of the account that uploaded it
   */
  Optional<String> findUploader(String contentUri);

  record SentMessage(String roomId, String sender, Instant sentAt) {}
}
