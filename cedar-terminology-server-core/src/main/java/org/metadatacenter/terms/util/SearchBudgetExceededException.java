package org.metadatacenter.terms.util;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;

/** A search or retrieval spent the whole of its {@link SearchBudget} before BioPortal had answered every call. */
public class SearchBudgetExceededException extends IOException {

  public SearchBudgetExceededException(String request, Duration limit) {
    super("The " + request + " did not finish within "
        + BigDecimal.valueOf(limit.toMillis(), 3).stripTrailingZeros().toPlainString() + " seconds");
  }
}
