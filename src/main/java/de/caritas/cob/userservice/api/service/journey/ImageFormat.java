package de.caritas.cob.userservice.api.service.journey;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

record ImageFormat(String contentType, int width, int height) {

  private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

  static Optional<ImageFormat> read(byte[] bytes) {
    if (bytes == null) {
      return Optional.empty();
    }
    Optional<ImageFormat> format;
    if (startsWith(bytes, PNG)) {
      format = png(bytes);
    } else if (bytes.length > 3
        && (bytes[0] & 0xFF) == 0xFF
        && (bytes[1] & 0xFF) == 0xD8
        && (bytes[2] & 0xFF) == 0xFF) {
      format = jpeg(bytes);
    } else if (ascii(bytes, 0, "RIFF") && ascii(bytes, 8, "WEBP")) {
      format = webp(bytes);
    } else {
      format = Optional.empty();
    }
    return format.filter(found -> found.width() > 0 && found.height() > 0);
  }

  private static Optional<ImageFormat> png(byte[] bytes) {
    if (bytes.length < 24 || !ascii(bytes, 12, "IHDR")) {
      return Optional.empty();
    }
    return Optional.of(
        new ImageFormat("image/png", bigEndian(bytes, 16, 4), bigEndian(bytes, 20, 4)));
  }

  private static Optional<ImageFormat> jpeg(byte[] bytes) {
    var index = 2;
    while (index + 3 < bytes.length) {
      if ((bytes[index] & 0xFF) != 0xFF) {
        return Optional.empty();
      }
      var marker = bytes[index + 1] & 0xFF;
      if (marker == 0xFF) {
        index++;
        continue;
      }
      if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
        index += 2;
        continue;
      }
      if (marker == 0xD9 || marker == 0xDA) {
        return Optional.empty();
      }
      var length = bigEndian(bytes, index + 2, 2);
      if (isStartOfFrame(marker)) {
        if (index + 9 > bytes.length) {
          return Optional.empty();
        }
        return Optional.of(
            new ImageFormat(
                "image/jpeg", bigEndian(bytes, index + 7, 2), bigEndian(bytes, index + 5, 2)));
      }
      if (length < 2) {
        return Optional.empty();
      }
      index += 2 + length;
    }
    return Optional.empty();
  }

  private static boolean isStartOfFrame(int marker) {
    return marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
  }

  private static Optional<ImageFormat> webp(byte[] bytes) {
    if (bytes.length < 30) {
      return Optional.empty();
    }
    if (ascii(bytes, 12, "VP8 ")) {
      if ((bytes[23] & 0xFF) != 0x9D || (bytes[24] & 0xFF) != 0x01 || (bytes[25] & 0xFF) != 0x2A) {
        return Optional.empty();
      }
      return Optional.of(
          new ImageFormat(
              "image/webp",
              littleEndian(bytes, 26, 2) & 0x3FFF,
              littleEndian(bytes, 28, 2) & 0x3FFF));
    }
    if (ascii(bytes, 12, "VP8L")) {
      if ((bytes[20] & 0xFF) != 0x2F) {
        return Optional.empty();
      }
      var bits = littleEndian(bytes, 21, 4);
      return Optional.of(
          new ImageFormat("image/webp", (bits & 0x3FFF) + 1, ((bits >>> 14) & 0x3FFF) + 1));
    }
    if (ascii(bytes, 12, "VP8X")) {
      return Optional.of(
          new ImageFormat(
              "image/webp", littleEndian(bytes, 24, 3) + 1, littleEndian(bytes, 27, 3) + 1));
    }
    return Optional.empty();
  }

  private static boolean startsWith(byte[] bytes, byte[] prefix) {
    return bytes.length >= prefix.length
        && Arrays.equals(Arrays.copyOf(bytes, prefix.length), prefix);
  }

  private static boolean ascii(byte[] bytes, int offset, String text) {
    var expected = text.getBytes(StandardCharsets.US_ASCII);
    return bytes.length >= offset + expected.length
        && Arrays.equals(Arrays.copyOfRange(bytes, offset, offset + expected.length), expected);
  }

  private static int bigEndian(byte[] bytes, int offset, int length) {
    var value = 0;
    for (var index = 0; index < length; index++) {
      value = (value << 8) | (bytes[offset + index] & 0xFF);
    }
    return value;
  }

  private static int littleEndian(byte[] bytes, int offset, int length) {
    var value = 0;
    for (var index = length - 1; index >= 0; index--) {
      value = (value << 8) | (bytes[offset + index] & 0xFF);
    }
    return value;
  }
}
