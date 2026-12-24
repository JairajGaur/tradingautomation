package com.trading.option.execution;

import com.trading.option.OptionContract;
import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;

/** Execution boundary. The shared engine owns the portfolio and every trading decision. */
abstract class OptionBroker {
    record Ticket(String group, String entry, String target, String stop, OptionPlan plan, int contracts) {
        Ticket {
            if(contracts<1) contracts=1;
        }
        private static String id() { return UUID.randomUUID().toString().replace("-", ""); }
        static Ticket newTicket(OptionPlan plan) { return newTicket(plan,1); }
        static Ticket newTicket(OptionPlan plan,int contracts) { return new Ticket(id(), id(), id(), id(), plan, contracts); }
        BigDecimal quantity() { return BigDecimal.valueOf(contracts); }
    }

    record Detail(String id, String status, BigDecimal price, BigDecimal filled, String role, BigDecimal average,
                  @com.fasterxml.jackson.annotation.JsonIgnore String legId) {
        Detail(String id,String status,BigDecimal price,BigDecimal filled,String role,BigDecimal average) {
            this(id,status,price,filled,role,average,null);
        }
        boolean complete() { return complete(1); }
        boolean complete(int contracts) {
            return "FILLED".equals(status) && filled!=null && filled.compareTo(BigDecimal.valueOf(Math.max(contracts,1)))==0;
        }
        boolean dead() {
            return Set.of("CANCELLED","CANCELED","REJECTED","EXPIRED").contains(status)
                    && filled!=null && filled.signum()==0;
        }
        boolean working() {
            return !id.isBlank() && Set.of("WORKING","NEW","SUBMITTED").contains(status)
                    && filled != null && filled.signum() == 0;
        }
    }

    record Snapshot(Detail entry, Detail target, Detail stop) {}
    Snapshot snapshot(Ticket t) {
        return new Snapshot(read(t,t.entry()), read(t,t.target()), read(t,t.stop()));
    }

    void check(Ticket t, Snapshot s) {
        if (!s.entry.complete(t.contracts())
                || !"MASTER".equals(s.entry.role()) || !s.target.working() || !s.stop.working()
                || !"STOP_PROFIT".equals(s.target.role()) || !"STOP_LOSS".equals(s.stop.role())
                || s.target.price() == null || s.stop.price() == null
                || s.target.price().compareTo(t.plan.target()) != 0 || s.stop.price().compareTo(t.plan.stop()) < 0)
            throw new IllegalStateException("Bracket is not verifiably active");
    }


    void observe(OptionLedger.Position p, java.util.List<com.trading.model.Candle> bars, java.time.Instant last) {}
    // Broker routes must reconcile each bracket against aggregate contract holdings
    // before advertising support for multiple tickets on an underlying.
    boolean supportsIndependentAddons() { return false; }
    /** Before an add-on entry: only the engine's own open contracts on this underlying may exist. */
    void checkAddonExposure(OptionContract contract, Set<String> known) { throw new IllegalStateException("Add-ons unsupported"); }
    record ExternalFill(String entryOrder,String exitOrder,String execution,long opened,long closed,BigDecimal price) {}
    ExternalFill externalFill(Ticket ticket,Detail entry,Snapshot bracket,long submitted,long now) {
        throw new IllegalStateException("External execution unavailable");
    }
    abstract void place(Ticket ticket);
    abstract void checkExposure(OptionContract contract);
    abstract Detail read(Ticket ticket, String id);
    abstract Detail readClose(Ticket ticket, String id);
    abstract void cancelLeg(String id);
    abstract void closeLong(Ticket ticket, String id);
    abstract int held(Ticket ticket);
    abstract Snapshot tighten(Ticket ticket, BigDecimal stop, String expectedTargetId);
}
