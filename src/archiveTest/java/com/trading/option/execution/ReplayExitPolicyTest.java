package com.trading.option.execution;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import static org.junit.jupiter.api.Assertions.*;

class ReplayExitPolicyTest {
    @Test void bothExitsCapInitialRiskAndPreserveTighterStops() {
        var original=new OptionPlan("fixture",new BigDecimal("1.00"),new BigDecimal("1.50"),new BigDecimal("0.55"));
        var fixed=ReplayExitPolicy.plan(original,false);
        var trailing=ReplayExitPolicy.plan(original,true);
        assertEquals(new BigDecimal("0.80"),fixed.stop());
        assertEquals(fixed.stop(),trailing.stop());
        assertEquals(original.target(),fixed.target());
        assertEquals(ReplayExitPolicy.INACTIVE_TARGET,trailing.target());
        var tight=new OptionPlan("fixture",original.limit(),original.target(),new BigDecimal("0.90"));
        assertEquals(tight.stop(),ReplayExitPolicy.plan(tight,true).stop());
        var penny=new OptionPlan("fixture",new BigDecimal("0.04"),new BigDecimal("0.06"),new BigDecimal("0.01"));
        assertThrows(IllegalArgumentException.class,()->ReplayExitPolicy.plan(penny,true));
    }
}
