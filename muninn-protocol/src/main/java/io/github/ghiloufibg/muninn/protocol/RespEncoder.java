package io.github.ghiloufibg.muninn.protocol;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** Encodes values into a reusable buffer. */
public final class RespEncoder {

  private static final int INITIAL_CAPACITY = 1024;
  private static final int MAX_RETAINED_CAPACITY = 1024 * 1024;
  private static final byte[] CRLF = {'\r', '\n'};
  private static final byte[] TEXT_FORMAT = {'t', 'x', 't', ':'};

  private byte[] buffer = new byte[INITIAL_CAPACITY];
  private int length;
  private ProtocolVersion version = ProtocolVersion.RESP2;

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
      case Resp.MapReply map -> {
        writeHeader('%', map.keysAndValues().size() / 2, map.keysAndValues().size());
        map.keysAndValues().forEach(this::encode);
      }
      case Resp.KeyedReply keyed -> writeKeyed(keyed.keysAndValues());
      case Resp.SetReply set -> {
        writeHeader('~', set.members().size(), set.members().size());
        set.members().forEach(this::encode);
      }
      case Resp.PushMessage push -> {
        writeHeader('>', push.elements().size(), push.elements().size());
        push.elements().forEach(this::encode);
      }
      case Resp.PairsReply pairs -> writePairs(pairs.elements());
      case Resp.DoubleReply number -> writeDouble(number.value());
      case Resp.TextReply text -> writeText(text.value());
      case Resp.NullReply missing -> writeNull(missing);
    }
  }

  private void writeKeyed(final List<Resp> keysAndValues) {
    writeHeader('%', keysAndValues.size() / 2, keysAndValues.size() / 2);
    for (int i = 0; i < keysAndValues.size(); i += 2) {
      if (!isResp3()) {
        writeHeader('*', 2, 2);
      }
      encode(keysAndValues.get(i));
      encode(keysAndValues.get(i + 1));
    }
  }

  /** Applies to everything encoded from here on. */
  public void useVersion(final ProtocolVersion newVersion) {
    version = newVersion;
  }

  private boolean isResp3() {
    return version == ProtocolVersion.RESP3;
  }

  private void writeHeader(final char type, final int count, final int countAsArray) {
    writeLine(isResp3() ? type : '*', Integer.toString(isResp3() ? count : countAsArray));
  }

  private void writePairs(final List<Resp> elements) {
    if (!isResp3()) {
      writeArray(elements);
      return;
    }
    writeLine('*', Integer.toString(elements.size() / 2));
    for (int i = 0; i < elements.size(); i += 2) {
      writeArray(elements.subList(i, i + 2));
    }
  }

  private void writeDouble(final double value) {
    if (isResp3()) {
      writeLine(',', Numbers.format(value));
    } else {
      writeBulk(Bytes.of(Numbers.format(value)));
    }
  }

  private void writeText(final Bytes value) {
    if (!isResp3()) {
      writeBulk(value);
      return;
    }
    writeLine('=', Integer.toString(TEXT_FORMAT.length + value.length()));
    write(TEXT_FORMAT);
    write(value.array());
    write(CRLF);
  }

  private void writeNull(final Resp.NullReply missing) {
    if (isResp3()) {
      writeLine('_', "");
    } else {
      writeLine(missing == Resp.NullReply.BULK ? '$' : '*', "-1");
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
