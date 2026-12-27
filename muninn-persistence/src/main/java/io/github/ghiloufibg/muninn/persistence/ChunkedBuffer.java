package io.github.ghiloufibg.muninn.persistence;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Append-only memory buffer made of fixed-size chunks. Growing it never copies what is already
 * there, and it is not bound by the maximum array size.
 */
public final class ChunkedBuffer extends OutputStream {

  private static final int CHUNK_BYTES = 256 * 1024;

  private final List<byte[]> chunks = new ArrayList<>();
  private int usedInLast = CHUNK_BYTES;

  @Override
  public void write(final int value) {
    write(new byte[] {(byte) value}, 0, 1);
  }

  @Override
  public void write(final byte[] source, final int offset, final int length) {
    int copied = 0;
    while (copied < length) {
      if (usedInLast == CHUNK_BYTES) {
        chunks.add(new byte[CHUNK_BYTES]);
        usedInLast = 0;
      }
      final int count = Math.min(length - copied, CHUNK_BYTES - usedInLast);
      System.arraycopy(source, offset + copied, chunks.getLast(), usedInLast, count);
      usedInLast += count;
      copied += count;
    }
  }

  public long size() {
    return chunks.isEmpty() ? 0 : (chunks.size() - 1L) * CHUNK_BYTES + usedInLast;
  }

  /** Read-only views of the content, in order. */
  List<ByteBuffer> contents() {
    final List<ByteBuffer> buffers = new ArrayList<>(chunks.size());
    for (int i = 0; i < chunks.size(); i++) {
      final int length = i == chunks.size() - 1 ? usedInLast : CHUNK_BYTES;
      buffers.add(ByteBuffer.wrap(chunks.get(i), 0, length).asReadOnlyBuffer());
    }
    return buffers;
  }
}
