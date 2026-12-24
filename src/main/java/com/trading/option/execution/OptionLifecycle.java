package com.trading.option.execution;

import com.trading.option.execution.OptionBroker.Detail;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.function.Supplier;

/** One reconciliation step. Only IDs in the durable ticket are eligible for writes. */
final class OptionLifecycle {
    private final OptionLedger book;
    private final OptionLedger.Position state;
    private final OptionBroker broker;

    OptionLifecycle(OptionLedger book, OptionBroker broker, OptionLedger.Position position) {
        this.book=book;
        this.state=position;
        this.broker=broker;
    }

    private static void check(boolean condition) {
        if (!condition) throw new IllegalStateException("Option reconciliation requires broker review");
    }

    private void cancel(String id, Detail leg) throws IOException {
        check(leg.working());
        if (state.cancellations.add(id)) {
            book.save();
            broker.cancelLeg(id);
        }
    }

    private void settle(Detail entry, Detail exit, long now, String reason) throws IOException {
        check(entry.complete(state.active.contracts()) && exit.complete(state.active.contracts()) && entry.average()!=null && exit.average()!=null
                && entry.average().signum()>0 && exit.average().signum()>0);
        check(broker.held(state.active)==0);
        book.state.finish(state,exit.average(),now,reason);
        book.save();
    }

    void reconcile(long now, boolean flatten, boolean liquidationEnabled, boolean trail, Supplier<BigDecimal> nextStop) throws IOException {
        if (state==null || !book.state.positions.containsValue(state)) return;
        var ticket=state.active;
        var side=book.state.limits().contract(ticket.plan().symbol());
        // Paper fills can occur at the start of the submission candle.
        long start=state.simulated.isEmpty()?state.submitted:state.submitted/60*60;
        if (!book.state.research() && liquidationEnabled && !state.flatten && now-start>=side.holdMinutes*60) {
            state.timeExit=true;
            flatten=true;
        }
        if (flatten && !state.flatten) {
            state.flatten=true;
            book.save();
        }
        var entry=broker.read(ticket,ticket.entry());
        check("MASTER".equals(entry.role()));
        if (entry.dead()) {
            if(state.parentGroup!=null) check(broker.held(ticket)==0);
            else broker.checkExposure(com.trading.option.OptionContract.parse(ticket.plan().symbol()));
            book.state.finish(state,null,now,"cancelled");
            book.save();
            return;
        }
        if (entry.working()) {
            var expiry=com.trading.option.OptionContract.parse(ticket.plan().symbol()).expiry();
            if (state.flatten || !side.enabled() || (state.parentGroup!=null && book.state.addonParent(state)==null)
                    || now-state.submitted>=side.orderSeconds ||
                    book.state.cancelPending(expiry,java.time.Instant.ofEpochSecond(now)))
                cancel(ticket.entry(),entry);
            return;
        }
        check(entry.complete(ticket.contracts()));
        if (state.fill==null && entry.average()!=null && entry.average().signum()>0) {
            state.fill=entry.average();
            state.opened=now;
            book.state.messages.add(OptionReport.entry(book.state.mode,state));
            book.save();
        }
        if (state.fill!=null && entry.average()!=null) check(state.fill.compareTo(entry.average())==0);
        if (state.closeId!=null) {
            Detail close=broker.readClose(ticket,state.closeId);
            if (close.working()) return;
            settle(entry,close,now,state.timeExit?side.holdMinutes+"-minute limit":book.state.drawdownHalt?"daily drawdown":state.stockExit?"stock stop":state.levelExit?"ST rejection":"flatten");
            return;
        }
        var exits=new OptionBroker.Snapshot(entry,broker.read(ticket,ticket.target()),broker.read(ticket,ticket.stop()));
        var tp=exits.target();
        var sl=exits.stop();
        check("STOP_PROFIT".equals(tp.role()) && "STOP_LOSS".equals(sl.role()));
        if (tp.complete(ticket.contracts()) || sl.complete(ticket.contracts())) {
            check(!(tp.complete(ticket.contracts()) && sl.complete(ticket.contracts())));
            var other=tp.complete(ticket.contracts())?sl:tp;
            if (!other.dead()) {
                cancel(tp.complete(ticket.contracts())?ticket.stop():ticket.target(),other);
                return;
            }
            settle(entry,tp.complete(ticket.contracts())?tp:sl,now,tp.complete(ticket.contracts())?"target":"stop");
            return;
        }
        int held;
        try { held=broker.held(ticket); }
        catch(RuntimeException problem) {
            if(book.state.limits().reconcileExternal) {
                state.review=true;
                book.save();
            }
            throw problem;
        }
        if(held==0 && book.state.limits().reconcileExternal) {
            state.review=true;
            book.save();
            var fill=broker.externalFill(ticket,entry,exits,state.submitted,now);
            check(fill!=null && fill.price().signum()>0 && fill.opened()>=state.submitted
                    && fill.closed()>=fill.opened() && fill.closed()<=now
                    && book.state.externalFills.values().stream().noneMatch(f->f.exitOrder().equals(fill.exitOrder())
                    || !fill.execution().isBlank() && fill.execution().equals(f.execution())));
            // Never send a second sell. Wait for both owned siblings to be terminal.
            if(!tp.dead()) { cancel(ticket.target(),tp); return; }
            if(!sl.dead()) { cancel(ticket.stop(),sl); return; }
            check(broker.held(ticket)==0);
            state.opened=fill.opened();
            book.state.externalFills.put(ticket.entry(),fill);
            book.state.finish(state,fill.price(),fill.closed(),"Manual broker closure");
            book.save();
            return;
        }
        check(held==ticket.contracts());
        if(state.review) {
            // A delayed positions snapshot can briefly report zero just after entry.
            // Resume only with the original, intact bracket and no cancellation intent.
            check(state.cancellations.isEmpty() && state.pendingStop==null);
            broker.check(ticket,exits);
            check(state.targetId==null || state.targetId.equals(tp.id()));
            check(sl.price().compareTo(state.stop)>=0);
            state.review=false;
            book.save();
        }
        if (state.flatten || sl.dead() || tp.dead()) {
            check(liquidationEnabled);
            state.flatten=true;
            book.save();
            // Remove the target first. Leave the broker stop active until its sibling is terminal.
            if (!tp.dead()) { cancel(ticket.target(),tp); return; }
            if (!sl.dead()) { cancel(ticket.stop(),sl); return; }
            // Both exits have zero fills and confirmed terminal states. Recheck the holding.
            check(broker.held(ticket)==ticket.contracts());
            state.closeId=UUID.randomUUID().toString().replace("-","");
            book.save();
            broker.closeLong(ticket,state.closeId);
            return;
        }
        broker.check(ticket,exits);
        if (state.targetId==null) {
            state.targetId=tp.id();
            book.save();
        }
        check(tp.id().equals(state.targetId));
        check(sl.price().compareTo(state.stop)>=0);
        state.stop=sl.price();
        if (state.pendingStop!=null) {
            check(sl.price().compareTo(state.pendingStop)==0);
            state.pendingStop=null;
            book.save();
        }
        if (!trail || state.stopMinute>=now/60) return;
        var next=nextStop.get();
        state.stopMinute=now/60;
        if (next==null || next.compareTo(sl.price())<=0 || next.compareTo(tp.price())>=0) {
            book.save();
            return;
        }
        // A newly calculated floor may already have been crossed by the close.
        // Use the normal exit sequence instead of claiming a retroactive stop fill.
        if(state.mark!=null && state.markTime==now/60*60-60 && state.mark.compareTo(next)<=0) {
            check(liquidationEnabled);
            reconcile(now,true,true,false,()->null);
            return;
        }
        state.pendingStop=next;
        book.save();
        var after=broker.tighten(ticket,next,state.targetId);
        broker.check(ticket,after);
        check(state.targetId.equals(after.target().id()) && next.compareTo(after.stop().price())==0);
        state.stop=after.stop().price();
        state.pendingStop=null;
        book.save();
    }
}
