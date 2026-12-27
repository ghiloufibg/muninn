package io.github.ghiloufibg.muninn.core.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class LoggingConfigurationTest {

  @Test
  void muninn_loggers_default_to_info() {
    final Logger logger = LoggerFactory.getLogger("io.github.ghiloufibg.muninn.server");

    assertThat(logger.isInfoEnabled()).isTrue();
    assertThat(logger.isDebugEnabled()).isFalse();
  }

  @Test
  void third_party_loggers_default_to_warn() {
    final Logger logger = LoggerFactory.getLogger("com.example.library");

    assertThat(logger.isWarnEnabled()).isTrue();
    assertThat(logger.isInfoEnabled()).isFalse();
  }
}
