package io.github.ghiloufibg.muninn.core.exception;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class MuninnExceptionsTest {

  @Test
  void every_exception_is_unchecked_and_carries_a_message() {
    final List<Exception> exceptions =
        List.of(
            new MuninnProtocolException("bad frame"),
            new MuninnCommandException("wrong number of arguments"),
            new MuninnTypeException(),
            new MuninnPersistenceException("bad checksum"));

    assertThat(exceptions)
        .allSatisfy(
            exception -> {
              assertThat(exception).isInstanceOf(RuntimeException.class);
              assertThat(exception.getMessage()).isNotBlank();
            });
  }

  @Test
  void persistence_exception_preserves_the_io_cause() {
    final IOException cause = new IOException("disk full");

    assertThat(new MuninnPersistenceException("snapshot failed", cause)).hasCause(cause);
  }
}
