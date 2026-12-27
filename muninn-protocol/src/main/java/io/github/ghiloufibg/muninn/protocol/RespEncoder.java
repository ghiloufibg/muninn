package io.github.ghiloufibg.muninn.protocol;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** Encodes values as RESP2 into a reusable buffer. */
public final class RespEncoder {

  private static final int INITIAL_CAPACITY = 1024;
  private static final int MAX_RETAINED_CAPACITY = 1024 * 1024;
  private static final byte[] CRLF = {'\r', '\n'};

  private byte[] buffer = new byte[INITIAL_CAPACITY];
  private int length;

  public int length() {
    return length;
  }

  public void encode(final Resp value) {
    switch (value) {
      case Resp.SimpleString simple -> writeLine('+', singleLine(simple.value()));
      case Resp.ErrorReply error -> writeLine('-', singleLine(error.message()));
      case Resp.IntegerReply integer -> writeLine(':', Long.toString(integer.value()));
      case Resp.BulkString bulk -> writeBulk(bulk.value());
      case Resp.ArrayReply array -> writeArray(array.elements());
      case Resp.MapReply map -> writeArray(map.keysAndValues());
      case Resp.SetReply set -> writeArray(set.members());
      case Resp.NullReply.BULK -> writeLine('$', "-1");
      case Resp.NullReply.ARRAY -> writeLine('*', "-1");
    }
  }

  public void encodeRequest(final List<Bytes> arguments) {
    writeLine('*', Integer.toString(arguments.size()));
    arguments.forEach(this::writeBulk);
  }

  /** Writes out and discards everything encoded so far. */
  public void drainTo(final OutputStream output) throws IOException {
    output.write(buffer, 0, length);
    clear();
  }

  /** A read-only view, valid until the next change to this encoder. */
  public ByteBuffer contents() {
    return ByteBuffer.wrap(buffer, 0, length).asReadOnlyBuffer();
  }

  public void clear() {
    length = 0;
    if (buffer.length > MAX_RETAINED_CAPACITY) {
      buffer = new byte[INITIAL_CAPACITY];
    }
  }

  private void writeArray(final List<Resp> elements) {
    writeLine('*', Integer.toString(elements.size()));
    elements.forEach(this::encode);
  }

  private void writeBulk(final Bytes value) {
    writeLine('$', Integer.toString(value.length()));
    write(value.array());
    write(CRLF);
  }

  private void writeLine(final char type, final String text) {
    write(new byte[] {(byte) type});
    write(text.getBytes(StandardCharsets.UTF_8));
    write(CRLF);
  }

  private void write(final byte[] bytes) {
    final int newLength = Math.addExact(length, bytes.length);
    if (newLength > buffer.length) {
      final long doubled = Math.min(buffer.length * 2L, Integer.MAX_VALUE - 8);
      buffer = Arrays.copyOf(buffer, (int) Math.max(newLength, doubled));
    }
    System.arraycopy(bytes, 0, buffer, length, bytes.length);
    length = newLength;
  }

  // Error messages can quote client input, which must not be able to forge a second reply.
  private static String singleLine(final String text) {
    return text.replace('\r', ' ').replace('\n', ' ');
  }
}
