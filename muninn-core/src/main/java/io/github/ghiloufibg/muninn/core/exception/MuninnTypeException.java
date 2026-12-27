package io.github.ghiloufibg.muninn.core.exception;

public class MuninnTypeException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public MuninnTypeException() {
    super("Operation against a key holding the wrong kind of value");
  }
}
