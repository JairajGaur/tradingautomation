package com.trading.option.execution;

import com.trading.model.Candle;
import com.trading.option.OptionContract;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** No network client. Only the session's persisted simulated orders can be matched. */
final class PaperOptionBroker extends OptionBroker {
    private final OptionLedger.State state;
    PaperOptionBroker(OptionLedger.State state) {
        this(state,OptionEngine.Rules.DEFAULT);
    }
    PaperOptionBroker(OptionLedger.State state,OptionEngine.Rules rules) {
        this.state=state;
        if("PAPER".equals(state.mode) && !rules.limits().paperGuardrails) state.enableResearch(this);
    }
    @Override boolean supportsIndependentAddons() { return true; }
    @Override void checkAddonExposure(OptionContract contract, java.util.Set<String> known) {
        if(known.contains(contract.occSymbol())) throw new IllegalStateException("Contract already open");
    }
    private OptionLedger.Position slot(Ticket t) {
        var p=state.position(t);
        if(p==null || !t.equals(p.active)) throw new IllegalStateException("Wrong paper ticket");
        return p;
    }
    private void working(Ticket t,String id,String role,BigDecimal price) {
        slot(t).simulated.put(id,new Detail(id,"WORKING",price,BigDecimal.ZERO,role,null));
    }
    private void fill(Ticket t,String id,BigDecimal price) {
        var leg=read(t,id);
        if(!leg.working() || price.signum()<=0) throw new IllegalStateException("Invalid paper fill");
        slot(t).simulated.put(id,new Detail(id,"FILLED",leg.price(),t.quantity(),leg.role(),price));
    }
    @Override void checkExposure(OptionContract contract) {
        if(state.positions.values().stream().anyMatch(p->OptionLedger.root(p.active).equals(contract.underlying()) && held(p.active)!=0))
            throw new IllegalStateException("Paper exposure");
    }
    @Override void place(Ticket t) {
        working(t,t.entry(),"MASTER",t.plan().limit());
        working(t,t.target(),"STOP_PROFIT",t.plan().target());
        working(t,t.stop(),"STOP_LOSS",t.plan().stop());
    }
    @Override Detail read(Ticket t,String id) { return slot(t).simulated.get(id); }
    @Override Detail readClose(Ticket t,String id) { return read(t,id); }
    @Override int held(Ticket t) {
        return read(t,t.entry()).complete(t.contracts()) && slot(t).simulated.values().stream()
                .noneMatch(d->!"MASTER".equals(d.role()) && d.complete(t.contracts())) ? t.contracts():0;
    }
    @Override void cancelLeg(String id) {
        for(var p:state.positions.values()) {
            var leg=p.simulated.get(id);
            if(leg!=null && leg.working()) {
                p.simulated.put(id,new Detail(id,"CANCELLED",leg.price(),BigDecimal.ZERO,leg.role(),null));
                return;
            }
        }
        throw new IllegalStateException("Unknown paper leg");
    }
    @Override Snapshot tighten(Ticket t,BigDecimal stop,String expectedTargetId) {
        var before=snapshot(t);
        check(t,before);
        if (!before.target().id().equals(expectedTargetId)) throw new IllegalStateException("Target changed");
        working(t,t.stop(),"STOP_LOSS",stop);
        return snapshot(t);
    }
    @Override void closeLong(Ticket t,String id) {
        var p=slot(t);
        if(held(t)!=t.contracts()) throw new IllegalStateException("Missing paper holding");
        working(t,id,"NORMAL",null);
        if(p.mark!=null && p.matched==p.markTime) fill(t,id,p.mark);
    }
    // Only fresh trades on an already confirmed paper holding can change protection.
    boolean quote(OptionLedger.Position p,String symbol,long millis,BigDecimal price,long now) {
        var t=p.active;
        if(!"PAPER".equals(state.mode) || !t.plan().symbol().equals(symbol) || p.fill==null
                || p.flatten || p.closeId!=null || p.pendingStop!=null || p.targetId==null
                || price==null || price.signum()<=0 || millis<=p.lastQuoteMillis
                || millis<p.opened*1000 || millis>now || now-millis>state.limits().quoteAge || held(t)!=t.contracts()) return false;
        var snap=snapshot(t);
        check(t,snap);
        if(!p.targetId.equals(snap.target().id()) || p.stop.compareTo(snap.stop().price())!=0) return false;
        p.lastQuoteMillis=millis;
        p.mark=price;
        p.markTime=millis/1000;
        if(price.compareTo(p.stop)<=0 || price.compareTo(t.plan().target())>=0) {
            boolean stop=price.compareTo(p.stop)<=0;
            fill(t,stop?t.stop():t.target(),stop?price:t.plan().target());
            cancelLeg(stop?t.target():t.stop());
            return true;
        }
        var next=OptionEngine.protectedPrice(p.fill,price,p.stop,state.limits().contract(symbol));
        if(next.compareTo(p.stop)>0 && next.compareTo(t.plan().target())<0) {
            var old=p.stop;
            var updated=tighten(t,next,p.targetId);
            if(!p.targetId.equals(updated.target().id())) throw new IllegalStateException("Target changed");
            // The completed candle may contain lows printed before this raise.
            p.priorStops.putIfAbsent(millis/60000*60,old);
            p.stop=updated.stop().price();
            state.messages.add(OptionReport.protection(p,old,price,millis));
        }
        return true;
    }

    @Override void observe(OptionLedger.Position p,List<Candle> candles,Instant last) {
        var t=p.active;
        if(p.simulated.isEmpty()) place(t);
        for(var c:candles) {
            long ts=c.timestamp().getEpochSecond();
            if(ts<=p.matched || ts<p.submitted/60*60 || c.timestamp().isAfter(last) || c.volume()<=0) continue;
            if(p.closeId!=null) {
                var close=readClose(t,p.closeId);
                if(close!=null && close.working()) fill(t,p.closeId,c.open());
                return;
            }
            var entry=read(t,t.entry());
            boolean newFill=entry.working();
            if(newFill) {
                if(state.entriesPaused || !state.limits().contract(t.plan().symbol()).enabled()) return;
                if(p.parentGroup!=null) {
                    var base=state.addonParent(p);
                    if(base==null || held(base.active)!=base.active.contracts()) return;
                }
                if(ts!=p.submitted/60*60 || c.low().compareTo(entry.price())>0) return;
                fill(t,t.entry(),entry.price());
            }
            if(held(t)==0) return;
            p.matched=ts;
            var stop=read(t,t.stop());
            var target=read(t,t.target());
            // Ambiguous OHLC order resolves against the position. No target credit on entry bar.
            var startingStop=p.priorStops.getOrDefault(ts,stop.price());
            // Quotes may have advanced the stop again in the following minute.
            for(var change:p.priorStops.entrySet())
                if(change.getKey()>ts) startingStop=startingStop.min(change.getValue());
            var closingStop=stop.price();
            for(var change:p.priorStops.entrySet())
                if(change.getKey()>ts) closingStop=closingStop.min(change.getValue());
            p.priorStops.keySet().removeIf(k->k<=ts);
            boolean oldHit=c.low().compareTo(startingStop)<=0;
            if(stop.working() && (oldHit || c.close().compareTo(closingStop)<=0)) {
                fill(t,t.stop(),oldHit?startingStop.min(c.open()):c.close());
                if(target.working()) cancelLeg(t.target());
                return;
            }
            if(!newFill && target.working() && c.high().compareTo(target.price())>=0) {
                fill(t,t.target(),target.price());
                if(stop.working()) cancelLeg(t.stop());
                return;
            }
        }
    }
}
