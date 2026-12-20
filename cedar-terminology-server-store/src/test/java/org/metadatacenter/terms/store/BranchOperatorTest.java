package org.metadatacenter.terms.store;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A branch operator's wire token, its parsing, and whether it admits the base term. */
public class BranchOperatorTest {

  @Test
  public void eachOperatorParsesFromAndPrintsAsItsToken() {
    for (BranchOperator operator : BranchOperator.values()) {
      assertEquals(Optional.of(operator), BranchOperator.fromText(operator.text()));
      assertEquals(operator.text(), operator.toString());
    }
    assertEquals("is-a", BranchOperator.IS_A.text());
    assertEquals("descendant-of", BranchOperator.DESCENDANT_OF.text());
    assertEquals("descendant-leaf", BranchOperator.DESCENDANT_LEAF.text());
  }

  @Test
  public void onlyTheExactTokenParses() {
    assertEquals(Optional.empty(), BranchOperator.fromText(null));
    assertEquals(Optional.empty(), BranchOperator.fromText(""));
    assertEquals(Optional.empty(), BranchOperator.fromText("IS-A"));
    assertEquals(Optional.empty(), BranchOperator.fromText(" is-a"));
    assertEquals(Optional.empty(), BranchOperator.fromText("IS_A"));
  }

  @Test
  public void onlyIsAAdmitsTheBaseTerm() {
    assertTrue(BranchOperator.IS_A.admitsBase());
    assertFalse(BranchOperator.DESCENDANT_OF.admitsBase());
    assertFalse(BranchOperator.DESCENDANT_LEAF.admitsBase());
  }
}
