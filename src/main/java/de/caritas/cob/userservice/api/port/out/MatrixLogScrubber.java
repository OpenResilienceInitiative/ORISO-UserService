package de.caritas.cob.userservice.api.port.out;

/** Takes the Matrix accounts, which name a person, out of a text before it is logged. */
public interface MatrixLogScrubber {

  /**
   * @param text any text, may be {@code null}
   * @return the text with each Matrix user id replaced by its log token
   */
  String scrub(String text);
}
