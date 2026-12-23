package de.caritas.cob.userservice.api.adapters.matrix;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/** Public status and fixed code only. Neither upstream details nor scanner output are sent. */
@Getter
public final class MatrixUploadException extends RuntimeException {
  private final HttpStatus status;

  private MatrixUploadException(HttpStatus status, String code) {
    super(code);
    this.status = status;
  }

  public static MatrixUploadException invalid() {
    return new MatrixUploadException(HttpStatus.BAD_REQUEST, "MEDIA_INVALID");
  }

  public static MatrixUploadException tooLarge() {
    return new MatrixUploadException(HttpStatus.PAYLOAD_TOO_LARGE, "MEDIA_TOO_LARGE");
  }

  public static MatrixUploadException rejected() {
    return new MatrixUploadException(HttpStatus.UNPROCESSABLE_ENTITY, "MEDIA_REJECTED");
  }

  public static MatrixUploadException unavailable() {
    return new MatrixUploadException(HttpStatus.SERVICE_UNAVAILABLE, "MEDIA_SCAN_UNAVAILABLE");
  }
}
