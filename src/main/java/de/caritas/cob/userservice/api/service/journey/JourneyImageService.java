package de.caritas.cob.userservice.api.service.journey;

import de.caritas.cob.userservice.api.model.JourneyImage;
import de.caritas.cob.userservice.api.port.out.JourneyImageRepository;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Pictures for the cards of the screen after the registration (ADR-040 decision 20). Only PNG, JPEG
 * and WebP are kept, recognised by their first bytes, never by the declared type or name: the
 * pictures are served from our own origin, so an SVG or HTML file must never get in.
 */
@Service
@RequiredArgsConstructor
public class JourneyImageService {

  public static final int MAX_BYTES = 1024 * 1024;

  static final Pattern ID =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  private final @NonNull JourneyImageRepository repository;

  public record Stored(String id, String contentType, Integer width, Integer height) {}

  public Stored store(byte[] bytes, String actor) {
    if (bytes != null && bytes.length > MAX_BYTES) {
      throw new IllegalArgumentException("image too large");
    }
    var format =
        ImageFormat.read(bytes)
            .orElseThrow(() -> new IllegalArgumentException("image type not allowed"));
    var image = new JourneyImage();
    image.setId(UUID.randomUUID().toString());
    image.setContentType(format.contentType());
    image.setData(bytes);
    image.setWidth(format.width());
    image.setHeight(format.height());
    image.setCreatedBy(actor);
    var saved = repository.save(image);
    return new Stored(saved.getId(), saved.getContentType(), saved.getWidth(), saved.getHeight());
  }

  public Optional<JourneyImage> find(String id) {
    return isId(id) ? repository.findById(id) : Optional.empty();
  }

  public boolean exists(String id) {
    return isId(id) && repository.existsById(id);
  }

  static boolean isId(Object id) {
    return id instanceof String text && ID.matcher(text).matches();
  }
}
