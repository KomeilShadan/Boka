package dev.komeil.boka.payment;

class ProviderFailure extends RuntimeException {
  private final boolean retryable;

  ProviderFailure(String code, boolean retryable) {
    super(code);
    this.retryable = retryable;
  }

  boolean retryable() {
    return retryable;
  }
}
