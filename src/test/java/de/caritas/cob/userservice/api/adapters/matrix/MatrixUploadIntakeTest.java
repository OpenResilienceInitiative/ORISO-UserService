package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.picture.ClamAvPictureScanner;
import de.caritas.cob.userservice.api.picture.PictureException;
import de.caritas.cob.userservice.api.picture.PictureIntake;
import de.caritas.cob.userservice.api.picture.PictureScannerProperties;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

@ExtendWith(MockitoExtension.class)
class MatrixUploadIntakeTest {
  @Mock private ClamAvPictureScanner scanner;

  private static MultipartFile sample() {
    return new MockMultipartFile("file", "memo.pdf", "application/pdf", new byte[] {1, 2, 3});
  }

  @Test
  void refusesWhenNoScanIsConfigured() {
    var disabled = new ClamAvPictureScanner(new PictureScannerProperties());
    try {
      assertThatThrownBy(() -> new MatrixUploadIntake(disabled).readClean(sample()))
          .isInstanceOf(MatrixUploadException.class)
          .hasMessage("MEDIA_SCAN_UNAVAILABLE");
    } finally {
      disabled.close();
    }
  }

  @Test
  void checksTheActualStreamWithABoundEvenWhenTheReportedSizeIsSmaller() throws Exception {
    var file = mock(MultipartFile.class);
    when(file.getSize()).thenReturn(1L);
    var input = new ByteArrayInputStream(new byte[PictureIntake.MAX_BYTES + 32]);
    when(file.getInputStream()).thenReturn(input);
    assertThatThrownBy(() -> new MatrixUploadIntake(scanner).readClean(file))
        .hasMessage("MEDIA_TOO_LARGE");
    assertThat(input.available()).isEqualTo(31);
    verifyNoInteractions(scanner);
  }

  @Test
  void rejectsOversizeMetadataBeforeOpeningTheFile() {
    var file = mock(MultipartFile.class);
    when(file.getSize()).thenReturn((long) PictureIntake.MAX_BYTES + 1);
    assertThatThrownBy(() -> new MatrixUploadIntake(scanner).readClean(file))
        .hasMessage("MEDIA_TOO_LARGE");
    verifyNoInteractions(scanner);
  }

  @Test
  void acceptsTheExactLimitAndReturnsOnlyBytesSeenByTheScanner() {
    var file = new MockMultipartFile("file", new byte[PictureIntake.MAX_BYTES]);
    var result = new MatrixUploadIntake(scanner).readClean(file);
    assertThat(result).hasSize(PictureIntake.MAX_BYTES);
    verify(scanner).scan(org.mockito.ArgumentMatchers.same(result));
  }

  @Test
  void refusesEmptyUnreadableAndTruncatedInput() throws Exception {
    var intake = new MatrixUploadIntake(scanner);
    var file = mock(MultipartFile.class);
    when(file.getSize()).thenReturn(10L);
    when(file.getInputStream())
        .thenThrow(new IOException("internal path"))
        .thenReturn(new ByteArrayInputStream(new byte[] {1}));
    for (var candidate :
        new MultipartFile[] {new MockMultipartFile("file", new byte[0]), file, file}) {
      assertThatThrownBy(() -> intake.readClean(candidate)).hasMessage("MEDIA_INVALID");
    }
    verifyNoInteractions(scanner);
  }

  @Test
  void refusesAnUnknownScannerOutcomeAndReleasesCapacityAfterErrors() {
    var intake = new MatrixUploadIntake(scanner);
    doThrow(PictureException.invalid())
        .doThrow(PictureException.unavailable())
        .doNothing()
        .when(scanner)
        .scan(any());
    for (int i = 0; i < 2; i++) {
      assertThatThrownBy(() -> intake.readClean(sample())).hasMessage("MEDIA_SCAN_UNAVAILABLE");
    }
    assertThat(intake.readClean(sample())).containsExactly(1, 2, 3);
  }

  @Test
  void saturationRefusesBeforeReadingAnotherFile() throws Exception {
    var intake = new MatrixUploadIntake(scanner);
    var started = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              started.countDown();
              if (!release.await(10, TimeUnit.SECONDS))
                throw new AssertionError("scan did not resume");
              return null;
            })
        .when(scanner)
        .scan(any());
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> intake.readClean(sample()));
      var second = pool.submit(() -> intake.readClean(sample()));
      try {
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        var extra = mock(MultipartFile.class);
        assertThatThrownBy(() -> intake.readClean(extra)).hasMessage("MEDIA_SCAN_UNAVAILABLE");
        verifyNoInteractions(extra);
      } finally {
        release.countDown();
      }
      assertThat(first.get(5, TimeUnit.SECONDS)).containsExactly(1, 2, 3);
      assertThat(second.get(5, TimeUnit.SECONDS)).containsExactly(1, 2, 3);
    }
    assertThat(intake.readClean(sample())).containsExactly(1, 2, 3);
  }
}
