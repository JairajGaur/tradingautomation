package com.trading.option.execution;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Exit experiment for an isolated, offline paper ledger. */
final class ReplayExitPolicy {
    // Keep the simulator's bracket reconciliation intact. Validate the archived
    // highs against this ceiling before replaying so the target cannot execute.
    static final BigDecimal INACTIVE_TARGET = new BigDecimal("1000000000.00");

    static OptionPlan plan(OptionPlan original, boolean trailingOnly) {
        var floor=original.limit().multiply(new BigDecimal("0.80")).setScale(2,RoundingMode.CEILING);
        if(floor.compareTo(original.limit())>=0)
            throw new IllegalArgumentException("Premium too small for a 20% stop at cent precision");
        return new OptionPlan(original.symbol(),original.limit(),
                trailingOnly?INACTIVE_TARGET:original.target(),original.stop().max(floor));
    }
}
