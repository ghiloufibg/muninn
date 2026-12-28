package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

/**
 * Estimates how many different elements it has seen, within about 1%, from 16,384 registers of six
 * bits. It is stored as a string, in the format of Redis: sparse while few registers are in use,
 * and otherwise dense.
 */
public final class HyperLogLog {

  private static final int INDEX_BITS = 14;
  private static final int REGISTERS = 1 << INDEX_BITS;
  private static final int HASH_BITS = 64 - INDEX_BITS;
  private static final int REGISTER_BITS = 6;
  private static final int MAX_REGISTER = (1 << REGISTER_BITS) - 1;
  private static final double BIAS_CORRECTION = 0.721347520444481703680;

  private static final byte[] MAGIC = "HYLL".getBytes(StandardCharsets.US_ASCII);
  private static final int ENCODING_AT = 4;
  private static final int CACHE_VALIDITY_AT = 15;
  private static final int HEADER_BYTES = 16;
  private static final byte DENSE = 0;
  private static final byte SPARSE = 1;
  private static final int DENSE_BYTES = HEADER_BYTES + REGISTERS * REGISTER_BITS / 8;
  private static final int MAX_SPARSE_BYTES = HEADER_BYTES + 3_000;

  private static final int MAX_SHORT_ZEROS = 64;
  private static final int MAX_VALUE_RUN = 4;
  private static final int MAX_SPARSE_VALUE = 32;

  private static final long HASH_SEED = 0xadc83b19L;
  private static final long HASH_FACTOR = 0xc6a4a7935bd1e995L;
  private static final int HASH_SHIFT = 47;

  private final byte[] registers;
  private boolean dense;

  private HyperLogLog(final byte[] registers, final boolean dense) {
    this.registers = registers;
    this.dense = dense;
  }

  public static HyperLogLog empty() {
    return new HyperLogLog(new byte[REGISTERS], false);
  }

  /** Tells whether a string claims to be in this format, though its content may be damaged. */
  public static boolean isMarked(final Bytes text) {
    if (text.length() < HEADER_BYTES
        || !Arrays.equals(text.slice(0, MAGIC.length).array(), MAGIC)) {
      return false;
    }
    final byte encoding = text.byteAt(ENCODING_AT);
    return encoding == SPARSE || encoding == DENSE && text.length() == DENSE_BYTES;
  }

  /** Empty if the string is damaged. */
  public static Optional<HyperLogLog> decode(final Bytes text) {
    if (!isMarked(text)) {
      return Optional.empty();
    }
    final byte[] data = text.array();
    return data[ENCODING_AT] == DENSE
        ? Optional.of(new HyperLogLog(decodeDense(data), true))
        : decodeSparse(data).map(registers -> new HyperLogLog(registers, false));
  }

  /** Four registers take up three bytes, starting with the lowest bits. */
  private static byte[] decodeDense(final byte[] data) {
    final byte[] registers = new byte[REGISTERS];
    int at = HEADER_BYTES;
    for (int i = 0; i < REGISTERS; i += 4) {
      final int group = data[at] & 0xff | (data[at + 1] & 0xff) << 8 | (data[at + 2] & 0xff) << 16;
      registers[i] = (byte) (group & MAX_REGISTER);
      registers[i + 1] = (byte) (group >> 6 & MAX_REGISTER);
      registers[i + 2] = (byte) (group >> 12 & MAX_REGISTER);
      registers[i + 3] = (byte) (group >> 18);
      at += 3;
    }
    return registers;
  }

  private static Optional<byte[]> decodeSparse(final byte[] data) {
    final byte[] registers = new byte[REGISTERS];
    int register = 0;
    int at = HEADER_BYTES;
    while (at < data.length) {
      final int code = data[at++] & 0xff;
      final int run;
      byte value = 0;
      if (code >= 0x80) {
        value = (byte) ((code >> 2 & 0x1f) + 1);
        run = (code & 0x3) + 1;
      } else if (code >= 0x40) {
        if (at == data.length) {
          return Optional.empty();
        }
        run = ((code & 0x3f) << 8 | data[at++] & 0xff) + 1;
      } else {
        run = code + 1;
      }
      if (register + run > REGISTERS) {
        return Optional.empty();
      }
      Arrays.fill(registers, register, register + run, value);
      register += run;
    }
    return register == REGISTERS ? Optional.of(registers) : Optional.empty();
  }

  /** Returns whether that changes the estimate. */
  public boolean add(final Bytes element) {
    final long hash = hash(element);
    final int index = index(hash);
    final byte rank = rank(hash);
    if (registers[index] >= rank) {
      return false;
    }
    registers[index] = rank;
    return true;
  }

  /**
   * Tells whether adding an element would change nothing, which is the usual case once there are
   * many. Looks at a single register, instead of decoding all of them.
   */
  public static boolean covers(final Bytes text, final Bytes element) {
    if (!isMarked(text)) {
      return false;
    }
    final byte[] data = text.array();
    final long hash = hash(element);
    final int index = index(hash);
    return (data[ENCODING_AT] == DENSE ? denseRegister(data, index) : sparseRegister(data, index))
        >= rank(hash);
  }

  private static int denseRegister(final byte[] data, final int index) {
    final int bit = index * REGISTER_BITS;
    final int at = HEADER_BYTES + bit / 8;
    final int next = at + 1 < data.length ? data[at + 1] & 0xff : 0;
    return (data[at] & 0xff | next << 8) >> bit % 8 & MAX_REGISTER;
  }

  /** Zero if the string ends before that register. */
  private static int sparseRegister(final byte[] data, final int index) {
    int end = 0;
    int at = HEADER_BYTES;
    while (at < data.length) {
      final int code = data[at++] & 0xff;
      if (code >= 0x80) {
        end += (code & 0x3) + 1;
        if (index < end) {
          return (code >> 2 & 0x1f) + 1;
        }
      } else if (code >= 0x40) {
        end += ((code & 0x3f) << 8 | (at < data.length ? data[at++] & 0xff : 0)) + 1;
      } else {
        end += code + 1;
      }
      if (index < end) {
        return 0;
      }
    }
    return 0;
  }

  private static int index(final long hash) {
    return (int) (hash & REGISTERS - 1);
  }

  private static byte rank(final long hash) {
    // The added bit bounds the result where all others are zero.
    final long rest = hash >>> INDEX_BITS | 1L << HASH_BITS;
    return (byte) (Long.numberOfTrailingZeros(rest) + 1);
  }

  /** Continues as if this had seen everything that the other one has. */
  public void merge(final HyperLogLog other) {
    for (int i = 0; i < REGISTERS; i++) {
      registers[i] = (byte) Math.max(registers[i], other.registers[i]);
    }
    dense |= other.dense;
  }

  /** The improved estimator by Otmar Ertl, which needs no correction for small or large numbers. */
  public long count() {
    final int[] histogram = new int[HASH_BITS + 2];
    for (final byte register : registers) {
      // Only a forged string has higher values.
      histogram[Math.min(register, HASH_BITS + 1)]++;
    }
    final double size = REGISTERS;
    double sum = size * tau((size - histogram[HASH_BITS + 1]) / size);
    for (int i = HASH_BITS; i >= 1; i--) {
      sum = (sum + histogram[i]) * 0.5;
    }
    sum += size * sigma(histogram[0] / size);
    return Math.round(BIAS_CORRECTION * size * size / sum);
  }

  private static double sigma(final double start) {
    if (start == 1) {
      return Double.POSITIVE_INFINITY;
    }
    double x = start;
    double y = 1;
    double sum = x;
    double previous;
    do {
      x *= x;
      previous = sum;
      sum += x * y;
      y += y;
    } while (previous != sum);
    return sum;
  }

  private static double tau(final double start) {
    if (start == 0 || start == 1) {
      return 0;
    }
    double x = start;
    double y = 1;
    double sum = 1 - x;
    double previous;
    do {
      x = Math.sqrt(x);
      previous = sum;
      y *= 0.5;
      sum -= (1 - x) * (1 - x) * y;
    } while (previous != sum);
    return sum / 3;
  }

  public Bytes encode() {
    if (!dense) {
      final Optional<Bytes> sparse = encodeSparse();
      if (sparse.isPresent()) {
        return sparse.get();
      }
    }
    final byte[] data = Arrays.copyOf(header(DENSE), DENSE_BYTES);
    int at = HEADER_BYTES;
    for (int i = 0; i < REGISTERS; i += 4) {
      final int group =
          registers[i] | registers[i + 1] << 6 | registers[i + 2] << 12 | registers[i + 3] << 18;
      data[at] = (byte) group;
      data[at + 1] = (byte) (group >> 8);
      data[at + 2] = (byte) (group >> 16);
      at += 3;
    }
    return Bytes.wrap(data);
  }

  /** Empty if the registers do not fit into that form. */
  private Optional<Bytes> encodeSparse() {
    final ByteArrayOutputStream output = new ByteArrayOutputStream();
    output.writeBytes(header(SPARSE));
    int start = 0;
    while (start < REGISTERS) {
      final byte value = registers[start];
      int end = start + 1;
      while (end < REGISTERS
          && registers[end] == value
          && (value == 0 || end - start < MAX_VALUE_RUN)) {
        end++;
      }
      final int run = end - start - 1;
      if (value > MAX_SPARSE_VALUE) {
        return Optional.empty();
      } else if (value > 0) {
        output.write(0x80 | value - 1 << 2 | run);
      } else if (run < MAX_SHORT_ZEROS) {
        output.write(run);
      } else {
        output.write(0x40 | run >> 8);
        output.write(run);
      }
      if (output.size() > MAX_SPARSE_BYTES) {
        return Optional.empty();
      }
      start = end;
    }
    return Optional.of(Bytes.wrap(output.toByteArray()));
  }

  /** Says that no count is cached, as Redis would otherwise trust an outdated one. */
  private static byte[] header(final byte encoding) {
    final byte[] header = Arrays.copyOf(MAGIC, HEADER_BYTES);
    header[ENCODING_AT] = encoding;
    header[CACHE_VALIDITY_AT] = (byte) 0x80;
    return header;
  }

  /** MurmurHash64A, which Redis uses as well. */
  private static long hash(final Bytes element) {
    final byte[] data = element.array();
    long hash = HASH_SEED ^ data.length * HASH_FACTOR;
    final int tail = data.length - data.length % 8;
    for (int at = 0; at < tail; at += 8) {
      long block = littleEndian(data, at, 8) * HASH_FACTOR;
      block ^= block >>> HASH_SHIFT;
      hash = (hash ^ block * HASH_FACTOR) * HASH_FACTOR;
    }
    if (tail < data.length) {
      hash = (hash ^ littleEndian(data, tail, data.length - tail)) * HASH_FACTOR;
    }
    hash = (hash ^ hash >>> HASH_SHIFT) * HASH_FACTOR;
    return hash ^ hash >>> HASH_SHIFT;
  }

  private static long littleEndian(final byte[] data, final int from, final int length) {
    long value = 0;
    for (int i = length - 1; i >= 0; i--) {
      value = value << 8 | data[from + i] & 0xff;
    }
    return value;
  }
}
