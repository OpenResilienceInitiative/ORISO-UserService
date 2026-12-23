package de.caritas.cob.userservice.api.adapters.matrix;

import de.caritas.cob.userservice.api.picture.ClamAvPictureScanner;
import de.caritas.cob.userservice.api.picture.PictureException;
import de.caritas.cob.userservice.api.picture.PictureIntake;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

/**
 * The legacy server upload shares the loopback scanner and its byte limit with pictures. Scan
 * plaintext once, and hand the very same bytes to the Matrix transport.
 */
@Component
@RequiredArgsConstructor
public class MatrixUploadIntake {
  private final ClamAvPictureScanner scanner;
  private final Semaphore slots = new Semaphore(2);

  public byte[] readClean(MultipartFile file) {
    if (!slots.tryAcquire()) throw MatrixUploadException.unavailable();
    try {
      long size = file.getSize();
      if (size <= 0) throw MatrixUploadException.invalid();
      if (size > PictureIntake.MAX_BYTES) throw MatrixUploadException.tooLarge();
      byte[] content;
      try (var input = file.getInputStream()) {
        content = input.readNBytes(PictureIntake.MAX_BYTES + 1);
      }
      if (content.length > PictureIntake.MAX_BYTES) throw MatrixUploadException.tooLarge();
      if (size != content.length) throw MatrixUploadException.invalid();
      scanner.scan(content);
      return content;
    } catch (IOException e) {
      throw MatrixUploadException.invalid();
    } catch (PictureException e) {
      if (e.getStatus() == HttpStatus.UNPROCESSABLE_ENTITY) throw MatrixUploadException.rejected();
      throw MatrixUploadException.unavailable();
    } finally {
      slots.release();
    }
  }
}
