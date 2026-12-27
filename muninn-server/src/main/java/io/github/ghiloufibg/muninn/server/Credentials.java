package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import java.security.MessageDigest;

/** The one password that protects the server, if any. */
final class Credentials {

  private static final Bytes DEFAULT_USER = Bytes.of("default");

  private Bytes password;

  Credentials(final String password) {
    change(password);
  }

  void change(final String newPassword) {
    password = Bytes.of(newPassword);
  }

  boolean areRequired() {
    return password.length() > 0;
  }

  void verify(final ConnectionCommand.Authenticate attempt) {
    if (!areRequired() && attempt.username().isEmpty()) {
      throw new MuninnCommandException("AUTH called without any password configured");
    }
    final boolean isKnownUser = attempt.username().orElse(DEFAULT_USER).equals(DEFAULT_USER);
    // Comparing in constant time keeps response times from revealing how much of a guess is right.
    final boolean isCorrect = MessageDigest.isEqual(password.array(), attempt.password().array());
    if (!isKnownUser || areRequired() && !isCorrect) {
      throw new MuninnCommandException(
          "WRONGPASS", "invalid username-password pair or user is disabled.");
    }
  }
}
