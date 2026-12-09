package de.caritas.cob.userservice.api.service.journey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.JourneyImage;
import de.caritas.cob.userservice.api.port.out.JourneyImageRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class JourneyImageServiceTest {

  @Mock private JourneyImageRepository repository;
  @InjectMocks private JourneyImageService service;

  @BeforeEach
  void saveEchoes() {
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
  }

  @Test
  void keepsAPngWithItsSize() throws IOException {
    var stored = service.store(ImageSamples.encoded("png", 120, 90), "admin");

    assertThat(stored.contentType()).isEqualTo("image/png");
    assertThat(stored.width()).isEqualTo(120);
    assertThat(stored.height()).isEqualTo(90);
    assertThat(stored.id()).matches(JourneyImageService.ID);
    var saved = ArgumentCaptor.forClass(JourneyImage.class);
    verify(repository).save(saved.capture());
    assertThat(saved.getValue().getCreatedBy()).isEqualTo("admin");
    assertThat(saved.getValue().getData()).startsWith((byte) 0x89, (byte) 'P');
  }

  @Test
  void keepsAJpegWithItsSize() throws IOException {
    var stored = service.store(ImageSamples.encoded("jpg", 64, 48), "admin");

    assertThat(stored.contentType()).isEqualTo("image/jpeg");
    assertThat(stored.width()).isEqualTo(64);
    assertThat(stored.height()).isEqualTo(48);
  }

  @Test
  void keepsAWebpOfEveryKindWithItsSize() {
    for (var webp :
        new byte[][] {
          ImageSamples.lossyWebp(1200, 900),
          ImageSamples.losslessWebp(1200, 900),
          ImageSamples.extendedWebp(1200, 900)
        }) {
      var stored = service.store(webp, "admin");
      assertThat(stored.contentType()).isEqualTo("image/webp");
      assertThat(stored.width()).isEqualTo(1200);
      assertThat(stored.height()).isEqualTo(900);
    }
  }

  @Test
  void refusesSvgGifHtmlAndEmptyFiles() {
    var svg =
        "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>"
            .getBytes(StandardCharsets.UTF_8);
    var html = "<!doctype html><script>alert(1)</script>".getBytes(StandardCharsets.UTF_8);
    var gif = "GIF89a\u0001\u0000\u0001\u0000".getBytes(StandardCharsets.ISO_8859_1);
    for (var bytes : new byte[][] {svg, html, gif, new byte[0], null}) {
      assertThatThrownBy(() -> service.store(bytes, "admin"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("image type not allowed");
    }
    verify(repository, never()).save(any());
  }

  @Test
  void refusesAFileThatOnlyStartsLikeAPicture() throws IOException {
    var png = ImageSamples.encoded("png", 10, 10);
    var truncated = Arrays.copyOf(png, 12);
    var notWebp = Arrays.copyOf(ImageSamples.lossyWebp(10, 10), 30);
    notWebp[23] = 0;
    for (var bytes :
        new byte[][] {truncated, notWebp, {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0}}) {
      assertThatThrownBy(() -> service.store(bytes, "admin")).hasMessage("image type not allowed");
    }
  }

  @Test
  void refusesMoreThanOneMebibyte() throws IOException {
    var png = ImageSamples.encoded("png", 10, 10);
    var exactly = Arrays.copyOf(png, JourneyImageService.MAX_BYTES);
    assertThat(service.store(exactly, "admin").contentType()).isEqualTo("image/png");

    var tooLarge = Arrays.copyOf(png, JourneyImageService.MAX_BYTES + 1);
    assertThatThrownBy(() -> service.store(tooLarge, "admin"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("image too large");
  }

  @Test
  void findsOnlyWellFormedIds() {
    var id = "3f2b8c1e-5a4d-4e7f-9b6a-1c2d3e4f5a6b";
    when(repository.findById(id)).thenReturn(Optional.of(new JourneyImage()));
    when(repository.existsById(id)).thenReturn(true);

    assertThat(service.find(id)).isPresent();
    assertThat(service.exists(id)).isTrue();
    for (var malformed : new String[] {null, "", "../etc/passwd", "1", id.toUpperCase()}) {
      assertThat(service.find(malformed)).isEmpty();
      assertThat(service.exists(malformed)).isFalse();
    }
    verify(repository, never()).findById("../etc/passwd");
  }
}
