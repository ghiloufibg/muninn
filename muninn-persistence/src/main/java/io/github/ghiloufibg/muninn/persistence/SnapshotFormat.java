package io.github.ghiloufibg.muninn.persistence;

/**
 * File layout: magic, version, the replication position if the version says so, then per database a
 * header and its entries, then an end marker and a CRC-32C of everything before it. Sizes are
 * variable-length integers.
 */
final class SnapshotFormat {

  static final byte[] MAGIC = {'M', 'U', 'N', 'I', 'N', 'N'};
  static final int VERSION = 1;
  static final int VERSION_WITH_POSITION = 2;
  static final int CHECKSUM_BYTES = Integer.BYTES;

  static final int TYPE_STRING = 0;
  static final int TYPE_LIST = 1;
  static final int TYPE_HASH = 2;
  static final int TYPE_SET = 3;
  static final int TYPE_SORTED_SET = 4;
  static final int TYPE_STREAM = 5;

  /** Stands for a number that cannot be told. */
  static final long UNKNOWN = -1;

  /** Added to an entry's type when an expiry follows it. */
  static final int EXPIRY_FLAG = 0x40;

  static final int DATABASE = 0xfe;
  static final int END = 0xff;

  private SnapshotFormat() {}
}
