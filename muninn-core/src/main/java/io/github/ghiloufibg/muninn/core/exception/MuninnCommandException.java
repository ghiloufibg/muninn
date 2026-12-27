package io.github.ghiloufibg.muninn.core.exception;

/** A command that cannot be executed. The code is the first word of the RESP error reply. */
public class MuninnCommandException extends RuntimeException {

  private static final long serialVersionUID = 1L;
  private static final String GENERIC_CODE = "ERR";

  private final String code;

  public MuninnCommandException(final String message) {
    this(GENERIC_CODE, message);
  }

  public MuninnCommandException(final String code, final String message) {
    super(message);
    this.code = code;
  }

  public String code() {
    return code;
  }
}
