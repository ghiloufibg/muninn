package io.github.ghiloufibg.muninn.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RString;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotFileTest {

  @TempDir private Path directory;
  private SnapshotFile file;

  @BeforeEach
  void createFile() {
    file = new SnapshotFile(directory.resolve("test.muninn"));
  }

  @Test
  void every_type_encoding_and_expiry_survives_a_round_trip() {
    final Keyspace original = Keyspaces.varied();
    file.write(SnapshotEncoder.encode(original));
    final Keyspace loaded = Keyspaces.empty();
    file.load(loaded);

    assertThat(Keyspaces.contents(loaded)).isEqualTo(Keyspaces.contents(original)).hasSize(16);
    assertThat(loaded.usedBytes()).isPositive();
  }

  @Test
  void an_empty_keyspace_round_trips() {
    file.write(SnapshotEncoder.encode(Keyspaces.empty()));
    final Keyspace loaded = Keyspaces.empty();
    file.load(loaded);

    assertThat(Keyspaces.contents(loaded)).isEmpty();
  }

  @Test
  void a_replication_position_is_kept_with_the_data() {
    final ReplicationPosition position =
        new ReplicationPosition(Bytes.of("history"), 5_000_000_000L, 300);
    file.write(SnapshotEncoder.encode(Keyspaces.varied(), Optional.of(position)));
    final Keyspace loaded = Keyspaces.empty();

    assertThat(file.load(loaded)).contains(position);
    assertThat(Keyspaces.contents(loaded)).isEqualTo(Keyspaces.contents(Keyspaces.varied()));

    file.write(SnapshotEncoder.encode(Keyspaces.empty()));
    assertThat(file.load(Keyspaces.empty())).isEmpty();
  }

  @Test
  void keys_that_expired_since_the_snapshot_are_not_loaded() {
    final Keyspace original = Keyspaces.empty();
    original.db(0).put(Bytes.of("k"), RString.of(1));
    original.db(0).expireAt(Bytes.of("k"), Keyspaces.NOW + 10);
    file.write(SnapshotEncoder.encode(original));

    final Keyspace later =
        new Keyspace(
            1,
            EncodingLimits.DEFAULT,
            () -> Instant.ofEpochMilli(Keyspaces.NOW + 10),
            new Random(1));
    file.load(later);

    assertThat(later.db(0).size()).isZero();
  }

  @Test
  void any_flipped_byte_is_detected_and_loads_nothing() throws IOException {
    final byte[] intact = smallSnapshot();
    for (int i = 0; i < intact.length; i++) {
      final byte[] damaged = intact.clone();
      damaged[i] ^= 0x20;
      assertCorrupt(damaged);
    }
  }

  @Test
  void any_truncation_is_detected() throws IOException {
    final byte[] intact = smallSnapshot();
    for (int length = 0; length < intact.length; length++) {
      assertCorrupt(Arrays.copyOf(intact, length));
    }
  }

  @Test
  void a_valid_checksum_does_not_excuse_invalid_content() {
    for (final byte[] body :
        new byte[][] {
          {'N', 'O', 'T', 'O', 'U', 'R', 1, -1},
          {'M', 'U', 'N', 'I', 'N', 'N', 9, -1},
          {'M', 'U', 'N', 'I', 'N', 'N', 1, 0, 1, 'k', 1, 'v', -1},
          {'M', 'U', 'N', 'I', 'N', 'N', 1, -2, 99, -1},
          {'M', 'U', 'N', 'I', 'N', 'N', 1, -2, 0, 9, 1, 'k', -1},
          {'M', 'U', 'N', 'I', 'N', 'N', 1, -2, 0, 0, -1, -1, -1, -1, 7, -1},
          {'M', 'U', 'N', 'I', 'N', 'N', 1, -2, 0, 0, 1, 'k'}
        }) {
      final ChunkedBuffer content = new ChunkedBuffer();
      content.write(body, 0, body.length);
      file.write(content);
      assertThatThrownBy(() -> file.load(Keyspaces.empty()))
          .as(Arrays.toString(body))
          .isInstanceOf(MuninnPersistenceException.class);
    }
  }

  @Test
  void writing_replaces_the_previous_file_and_leaves_no_temporary() throws IOException {
    file.write(SnapshotEncoder.encode(Keyspaces.varied()));
    file.write(SnapshotEncoder.encode(Keyspaces.empty()));

    try (var files = Files.list(directory)) {
      assertThat(files).containsExactly(file.path());
    }
    assertThat(Files.size(file.path())).isLessThan(20);
  }

  @Test
  void an_unwritable_location_is_reported() {
    final SnapshotFile unwritable = new SnapshotFile(directory.resolve("missing/test.muninn"));

    assertThatThrownBy(() -> unwritable.write(SnapshotEncoder.encode(Keyspaces.empty())))
        .isInstanceOf(MuninnPersistenceException.class);
  }

  private byte[] smallSnapshot() throws IOException {
    final Keyspace keyspace = Keyspaces.empty();
    keyspace.db(1).put(Bytes.of("key"), RString.of(Bytes.of("value")));
    keyspace.db(1).expireAt(Bytes.of("key"), Keyspaces.NOW + 10);
    file.write(SnapshotEncoder.encode(keyspace));
    return Files.readAllBytes(file.path());
  }

  private void assertCorrupt(final byte[] content) throws IOException {
    Files.write(file.path(), content);
    final Keyspace target = Keyspaces.empty();
    assertThatThrownBy(() -> file.load(target)).isInstanceOf(MuninnPersistenceException.class);
    assertThat(target.db(1).size()).isZero();
  }
}
