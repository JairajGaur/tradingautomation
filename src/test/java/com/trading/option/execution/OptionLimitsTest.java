package com.trading.option.execution;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class OptionLimitsTest {
    private static final LocalDate DAY=LocalDate.of(2026,12,18);
    private static final String AMD="AMD261218C00100000";
    private static final BigDecimal ONE=BigDecimal.ONE;
    private static final LocalTime CLOSE=LocalTime.of(16,0);
    private static OptionEngine.Rules rules(Map<String,String> values) {
        return OptionEngine.Rules.from(values::get);
    }

    @Test void negativeFloorTightensTheStopBeforeBreakeven() {
        var cfg=OptionEngine.Rules.from(Map.of("protection-steps","10/-10,20/0,30/10,40/20")::get).limits();
        var initial=new BigDecimal("0.80");                       // -20% initial stop
        assertEquals(initial,OptionEngine.protectedPrice(ONE,new BigDecimal("1.09"),initial,cfg));
        assertEquals(new BigDecimal("0.90"),OptionEngine.protectedPrice(ONE,new BigDecimal("1.10"),initial,cfg));
        assertEquals(new BigDecimal("1.00"),OptionEngine.protectedPrice(ONE,new BigDecimal("1.20"),initial,cfg));
        assertEquals(new BigDecimal("1.10"),OptionEngine.protectedPrice(ONE,new BigDecimal("1.30"),initial,cfg));
        assertEquals(new BigDecimal("1.20"),OptionEngine.protectedPrice(ONE,new BigDecimal("1.45"),initial,cfg));
        // A tighter existing stop is never loosened.
        assertEquals(new BigDecimal("0.95"),OptionEngine.protectedPrice(ONE,new BigDecimal("1.10"),new BigDecimal("0.95"),cfg));
        // Floors must still increase and stay above -100%.
        for(var bad:List.of("10/-100","10/-10,20/-10","10/-5,20/-10"))
            assertThrows(IllegalArgumentException.class,()->OptionEngine.Rules.from(Map.of("protection-steps",bad)::get));
    }
    @Test void customSymbolsApplyToBrokerAndPaper() {
        var env=new MockEnvironment().withProperty("app.option-execution.symbols","amd, spy,AMD")
                .withProperty("app.option-execution.next-day-eligible","AMD,NVDA")
                .withProperty("app.option-execution.setups","continuation");
        var cfg=OptionSessionPolicy.read(env).limits();
        assertEquals(List.of("AMD","SPY"),cfg.symbols);
        assertEquals(List.of("AMD"),cfg.nextDay);
        assertEquals(List.of("continuation"),cfg.setups);
        for(boolean paper:List.of(true,false)) {
            assertEquals("AMD",OptionPlan.contract(AMD,DAY,paper,false,cfg).underlying());
            assertThrows(IllegalArgumentException.class,()->OptionPlan.contract(AMD.replace("AMD","QQQ"),DAY,paper,false,cfg));
            assertNotNull(OptionPlan.contract(AMD,DAY.minusDays(1),paper,false,cfg));
        }
        assertThrows(IllegalArgumentException.class,()->OptionPlan.contract(AMD,DAY));
        assertEquals("AMD,SPY",new OptionSessionPolicy(env,null).policy().get("symbols"));
    }

    @Test void invalidSettingsRejectStartup() {
        Map.ofEntries(Map.entry("symbols","SPY,,QQQ"),Map.entry("max-positions","0"),Map.entry("paper-guardrails","yes"),
                Map.entry("min-premium","3"),Map.entry("stop-buffer-pct","100"),Map.entry("protection-steps","30/20,20/10"),
                Map.entry("max-entry-gap-pct","26"),Map.entry("entry-start","09:00"),Map.entry("setups","unknown"),
                Map.entry("volume-filter","yes"),Map.entry("stock-st-minutes","7"),
                Map.entry("contracts","0"))
                .forEach((k,v)->assertThrows(IllegalArgumentException.class,()->rules(Map.of(k,v)),k));
        assertThrows(IllegalArgumentException.class,()->rules(Map.of("contracts","101")));
    }

    @Test void customProtectionAndAutomatedDistance() {
        var cfg=rules(Map.of("target-pct","35","stop-buffer-pct","10","auto-distance","true",
                "protection-steps","10/5","max-premium","1.00","max-otm","0")).limits();
        var contract=OptionPlan.contract(AMD,DAY,false,false,rules(Map.of("symbols","AMD")).limits());
        var plan=OptionPlan.create(contract,ONE,new BigDecimal("0.80"),BigDecimal.valueOf(100),ONE,
                false,List.of(AMD),false,cfg);
        assertEquals(new BigDecimal("1.35"),plan.target());
        assertEquals(new BigDecimal("0.72"),plan.stop());
        assertFalse(OptionPlan.validPremium(new BigDecimal("1.01"),false,cfg));
        assertEquals(new BigDecimal("1.05"),OptionEngine.protectedPrice(ONE,new BigDecimal("1.10"),plan.stop(),cfg));
        assertThrows(IllegalArgumentException.class,()->OptionEngine.checkDistance(plan,AMD+"-fresh-x",null,null,cfg));
        assertDoesNotThrow(()->OptionEngine.checkDistance(plan,AMD+"-fresh-x",null,null));
    }

    @Test void reservationsAndExitsSurviveSymbolRemoval() throws Exception {
        var s=new OptionLedger.State();
        s.mode="LIVE";
        s.configure(rules(Map.of("symbols","AMD","daily-trade-limit","1")),CLOSE);
        var ticket=OptionBroker.Ticket.newTicket(new OptionPlan(AMD,ONE,ONE,ONE));
        s.reserve(ticket,"key",1);
        assertTrue(s.full());
        assertFalse(s.entriesHalted());
        s.configure(rules(Map.of("symbols","SPY","daily-loss-limit","5")),CLOSE);
        var position=s.positions.get("AMD");
        position.fill=ONE;
        s.finish(position,new BigDecimal("0.95"),2,"stop");
        assertTrue(s.entriesHalted());
        assertTrue(s.positions.isEmpty());
    }

    @Test void stopAfterTargetHaltsEntriesOnlyWhenTheSwitchIsOn() throws Exception {
        var off=new OptionLedger.State();
        off.mode="LIVE";
        off.configure(rules(Map.of("symbols","AMD")),CLOSE);
        var first=OptionBroker.Ticket.newTicket(new OptionPlan(AMD,ONE,ONE,ONE));
        off.reserve(first,"first",1);
        off.positions.get("AMD").fill=ONE;
        off.finish(off.positions.get("AMD"),new BigDecimal("2.00"),2,"target");
        assertFalse(off.entriesHalted());
        assertFalse(off.targetHalt);

        var on=new OptionLedger.State();
        on.mode="LIVE";
        on.configure(rules(Map.of("symbols","AMD","stop-after-target","true")),CLOSE);
        var ticket=OptionBroker.Ticket.newTicket(new OptionPlan(AMD,ONE,ONE,ONE));
        on.reserve(ticket,"target",1);
        on.positions.get("AMD").fill=ONE;
        on.finish(on.positions.get("AMD"),new BigDecimal("2.00"),2,"target");
        assertTrue(on.targetHalt);
        assertTrue(on.entriesHalted());
        assertThrows(IllegalStateException.class,()->on.reserve(
                OptionBroker.Ticket.newTicket(new OptionPlan(AMD,ONE,ONE,ONE)),"later",3));

        var stopped=new OptionLedger.State();
        stopped.mode="LIVE";
        stopped.configure(rules(Map.of("symbols","AMD","stop-after-target","true")),CLOSE);
        stopped.reserve(OptionBroker.Ticket.newTicket(new OptionPlan(AMD,ONE,ONE,ONE)),"stop",1);
        stopped.positions.get("AMD").fill=ONE;
        stopped.finish(stopped.positions.get("AMD"),new BigDecimal("0.80"),2,"stop");
        assertFalse(stopped.entriesHalted());

        on.configure(rules(Map.of("symbols","AMD","stop-after-target","false")),CLOSE);
        assertFalse(on.targetHalt);
        assertFalse(on.entriesHalted());
    }

    @Test void sizeByRiskChoosesOneOrTwoFromStopAndBuyingPower() {
        var s=new OptionLedger.State();
        s.mode="LIVE";
        s.initial=new BigDecimal("1000");
        s.configure(rules(Map.of("symbols","AMD","contracts","2","size-by-risk","true","daily-max-drawdown","150")),CLOSE);
        var tight=new OptionPlan(AMD,new BigDecimal("1.57"),new BigDecimal("3.14"),new BigDecimal("1.42"));
        assertEquals(2,s.entryContracts(tight,new BigDecimal("377.80")));
        assertEquals(1,s.entryContracts(tight,new BigDecimal("200")));
        assertEquals(0,s.entryContracts(tight,new BigDecimal("100")));
        var wide=new OptionPlan(AMD,new BigDecimal("1.57"),new BigDecimal("3.14"),new BigDecimal("0.70"));
        assertEquals(1,s.entryContracts(wide,new BigDecimal("377.80")));
        s.configure(rules(Map.of("symbols","AMD","contracts","2","size-by-risk","false","daily-max-drawdown","150")),CLOSE);
        assertEquals(2,s.entryContracts(tight,new BigDecimal("200")));
        assertFalse(rules(Map.of()).limits().sizeByRisk);
    }

    @Test void onlyPaperCanRunWithoutGuardrails() {
        for(String mode:List.of("PAPER","SANDBOX","LIVE")) for(boolean guarded:List.of(true,false)) {
            var s=new OptionLedger.State();
            s.mode=mode;
            var r=rules(Map.of("paper-guardrails",String.valueOf(guarded),"max-positions","1"));
            if(mode.equals("PAPER")) new PaperOptionBroker(s,r);
            s.configure(r,CLOSE);
            s.positions.put("SPY",new OptionLedger.Position());
            assertEquals(guarded || !mode.equals("PAPER"),s.full());
        }
    }
}
