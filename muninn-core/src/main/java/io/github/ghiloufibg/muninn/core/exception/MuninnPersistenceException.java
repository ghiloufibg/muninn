package io.github.ghiloufibg.muninn.core.exception;

public class MuninnPersistenceException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public MuninnPersistenceException(final String message) {
    super(message);
  }

  public MuninnPersistenceException(final String message, final Throwable cause) {
    super(message, cause);
  }
}
