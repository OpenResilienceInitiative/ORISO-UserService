package de.caritas.cob.userservice.api.service.journey;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import javax.imageio.ImageIO;

public final class ImageSamples {

  private ImageSamples() {}

  public static byte[] encoded(String format, int width, int height) throws IOException {
    var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    var out = new ByteArrayOutputStream();
    ImageIO.write(image, format, out);
    return out.toByteArray();
  }

  public static byte[] lossyWebp(int width, int height) {
    var chunk = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN);
    chunk.put(new byte[] {0x10, 0x02, 0x00, (byte) 0x9D, 0x01, 0x2A});
    chunk.putShort((short) width).putShort((short) height);
    return riff("VP8 ", chunk.array());
  }

  public static byte[] losslessWebp(int width, int height) {
    var chunk = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN);
    chunk.put((byte) 0x2F).putInt((width - 1) | ((height - 1) << 14));
    return riff("VP8L", chunk.array());
  }

  public static byte[] extendedWebp(int width, int height) {
    var chunk = new byte[10];
    putUint24(chunk, 4, width - 1);
    putUint24(chunk, 7, height - 1);
    return riff("VP8X", chunk);
  }

  private static void putUint24(byte[] bytes, int offset, int value) {
    bytes[offset] = (byte) value;
    bytes[offset + 1] = (byte) (value >> 8);
    bytes[offset + 2] = (byte) (value >> 16);
  }

  private static byte[] riff(String kind, byte[] chunk) {
    var file = ByteBuffer.allocate(20 + chunk.length).order(ByteOrder.LITTLE_ENDIAN);
    file.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(12 + chunk.length);
    file.put("WEBP".getBytes(StandardCharsets.US_ASCII));
    file.put(kind.getBytes(StandardCharsets.US_ASCII)).putInt(chunk.length).put(chunk);
    return file.array();
  }
}
