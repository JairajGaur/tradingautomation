package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.option.OptionContract;
import com.trading.option.execution.OptionBroker.Ticket;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import static java.nio.file.StandardOpenOption.*;

/** One account lock, one cash balance, independent ticket state for each ETF. */
final class OptionLedger implements AutoCloseable {
    static String root(Ticket t) { return OptionContract.parse(t.plan().symbol()).underlying(); }
    static BigDecimal notional(BigDecimal premium,int contracts) {
        return premium.movePointRight(2).multiply(BigDecimal.valueOf(Math.max(contracts,1)));
    }
    record Trade(Ticket ticket,String signal,long opened,long closed,BigDecimal entry,BigDecimal exit,
                 String reason,BigDecimal pnl) {}
    static final class Position {
        public Ticket active;
        public long submitted,opened,stopMinute;
        /** Latched once the entry Supertrend turns DOWN on a completed bar after the fill. */
        public boolean trendBroken;
        public String signal,closeId,targetId;
        public BigDecimal pendingStop,stop,fill,mark;
        public Set<String> cancellations=new HashSet<>();
        public boolean review;
        public boolean flatten,timeExit,stockExit,levelExit;
        public BigDecimal stockStop;
        public long stockReference;
        public Map<String,OptionBroker.Detail> simulated=new HashMap<>();
        public long matched,markTime,lastQuoteMillis;
        // A fresh live quote can be newer than the completed bar used for trailing.
        public long riskQuoteMillis;
        public BigDecimal riskQuote;
        BigDecimal riskPrice() {
            if(riskQuote!=null && riskQuoteMillis>=(markTime+60)*1000) return riskQuote;
            if(markTime!=0 && markTime+60<=submitted) return null;
            return mark;
        }
        public Map<Long,BigDecimal> priorStops=new HashMap<>();
        public String parentGroup;
        public Set<String> addedSetups=new HashSet<>();
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties({"entryHalt","lossHalt"}) // Legacy session flags
    static final class State {
        public String date,mode;
        public BigDecimal initial=BigDecimal.valueOf(1000),peak=initial,low=initial,drawdown=BigDecimal.ZERO;
        public Map<String,OptionBroker.ExternalFill> externalFills=new HashMap<>();
        public List<Trade> trades=new ArrayList<>();
        public Map<String,BigDecimal> waitingPremiums=new HashMap<>();
        public Set<String> skippedEntries=new HashSet<>();
        public Set<String> alerted=new HashSet<>();
        public List<String> messages=new ArrayList<>();
        public Map<String,Position> positions=new LinkedHashMap<>();
        public long scanned;
        public int gaps,checks,missingStopLines;
        public boolean done;

        BigDecimal realized() {
            return trades.stream().map(Trade::pnl).reduce(BigDecimal.ZERO,BigDecimal::add);
        }

        BigDecimal marked() {
            var value=realized();
            for (var p:positions.values()) {
                var price=p.riskPrice();
                if(price!=null && p.fill!=null)
                    value=value.add(notional(price.subtract(p.fill),p.active.contracts()));
            }
            return value;
        }

        void markEquity() {
            var value=initial.add(marked());
            peak=peak.max(value);
            low=low.min(value);
            drawdown=drawdown.max(peak.subtract(value));
            checkDrawdown();
        }

        // Enabled only by the simulated broker on each open. Never deserialize a risk bypass.
        private transient boolean research;
        void enableResearch(PaperOptionBroker simulator) {
            if(simulator==null || !"PAPER".equals(mode)) throw new IllegalStateException("Expected paper ledger");
            research=true;
            profitHalt=false;
            drawdownHalt=false;
        }
        boolean research() { return research; }
        public boolean drawdownHalt;
        private void checkDrawdown() {
            if(!research && !drawdownHalt && drawdown.compareTo(rules.maxDrawdown())>=0) {
                drawdownHalt=true;
                messages.add(mode+" DRAWDOWN HALT | $"+drawdown+" / $"+rules.maxDrawdown()
                        +" | Realized $"+realized()+" | Unrealized $"+marked().subtract(realized())
                        +" | Cancel pending entries and exit strategy positions. Entries blocked for the session.");
            }
        }

        transient boolean entriesPaused;
        boolean entriesHalted() {
            if(entriesPaused || positions.values().stream().anyMatch(p->p.review)) return true;
            if(limits().paused()) return true;
            if(research) return false;
            if(drawdownHalt || goalReached() || targetReached() || entryLimitHalt) return true;
            int streak=0;
            for(int i=trades.size()-1;i>=0 && trades.get(i).pnl().signum()<0;i--) streak++;
            var cfg=limits();
            if((cfg.dailyLoss.signum()>0 && realized().compareTo(cfg.dailyLoss.negate())<=0)
                    || (cfg.lossStreak>0 && streak>=cfg.lossStreak)
                    || (cfg.dailyTrades>0 && trades.size()>=cfg.dailyTrades)) {
                entryLimitHalt=true;
                messages.add(mode+" ENTRY HALT | completed "+trades.size()+" | consecutive losses "+streak+" | realized $"+realized());
            }
            return entryLimitHalt;
        }

        // Both automatic and manual entries reserve before submission under the journal lock.
        // Pending or unresolved tickets consume a slot until reconciled. Exits remain allowed.
        OptionLimits limits() { return rules.limits(); }
        private transient OptionEngine.Rules rules=OptionEngine.Rules.DEFAULT;
        private transient java.time.LocalTime close=java.time.LocalTime.of(16,0);
        public boolean profitHalt,targetHalt,entryLimitHalt;
        void configure(OptionEngine.Rules policy,java.time.LocalTime sessionClose) {
            rules=policy;
            if(limits().paperGuardrails) research=false;
            close=sessionClose;
            checkDrawdown();
            goalReached();
            targetReached();
        }
        boolean goalReached() {
            if(!research && !profitHalt && realized().compareTo(rules.goal())>=0) {
                profitHalt=true;
                messages.add(mode+" daily profit goal reached at $"+realized()+". Entries halted for the session.");
            }
            return profitHalt;
        }
        boolean targetReached() {
            // Off restores the prior session behavior even after a target exit.
            if(research || !limits().stopAfterTarget) {
                targetHalt=false;
                return false;
            }
            if(!targetHalt && trades.stream().anyMatch(t->"target".equals(t.reason()))) {
                targetHalt=true;
                messages.add(mode+" profit target reached. Entries halted for the session.");
            }
            return targetHalt;
        }
        boolean cancelPending(LocalDate expiry,java.time.Instant now) {
            if(entriesPaused || limits().paused() || positions.values().stream().anyMatch(p->p.review)) return true;
            if(research) {
                var et=now.atZone(java.time.ZoneId.of("America/New_York"));
                return expiry.isBefore(et.toLocalDate()) || !et.toLocalTime().isBefore(close.minusMinutes(limits().paperExitMinutes));
            }
            return entriesHalted() || rules.expired(expiry,now,close)
                    || !now.atZone(java.time.ZoneId.of("America/New_York")).toLocalTime()
                        .isBefore(rules.adjust(rules.end(),close));
        }
        boolean full() {
            return entriesHalted() || !research && (positions.size() >= limits().positions
                    || (limits().dailyTrades>0 && trades.size()+positions.size()>=limits().dailyTrades));
        }

        BigDecimal cash() {
            var cash=initial.add(realized());
            for (var p:positions.values()) {
                var cost=p.fill==null?p.active.plan().limit():p.fill;
                cash=cash.subtract(notional(cost,p.active.contracts()));
            }
            return cash;
        }
        boolean affordable(OptionPlan plan) { return affordable(plan,limits().contracts); }
        boolean affordable(OptionPlan plan,int contracts) {
            if(research) return true;
            return notional(plan.limit(),contracts).compareTo(cash())<=0;
        }
        /** Largest new-ticket quantity that fits funds and remaining drawdown. 0 means skip. */
        int entryContracts(OptionPlan plan,BigDecimal buyingPower) {
            int max=Math.max(limits().contracts,1);
            if(research || !limits().sizeByRisk) return max;
            var funds=cash();
            if(buyingPower!=null) funds=funds.min(buyingPower);
            var room=rules.maxDrawdown().subtract(drawdown);
            var risk=plan.limit().subtract(plan.stop());
            for(int n=max;n>=1;n--) {
                if(notional(plan.limit(),n).compareTo(funds)>0) continue;
                if(risk.signum()<=0 || notional(risk,n).compareTo(room)>0) continue;
                return n;
            }
            return 0;
        }
        boolean fitsEntry(Ticket ticket,BigDecimal buyingPower) {
            if(!affordable(ticket.plan(),ticket.contracts())) return false;
            if(research || !limits().sizeByRisk) return ticket.contracts()==limits().contracts;
            return ticket.contracts()==entryContracts(ticket.plan(),buyingPower) && ticket.contracts()>=1;
        }

        boolean rootOccupied(String etf) {
            return positions.values().stream().anyMatch(p->root(p.active).equals(etf));
        }

        private static String addonSetup(String key,String symbol) {
            if(key.startsWith(symbol+"-reversal-")) return "reversal";
            if(key.startsWith(symbol+"-continuation-")) return "continuation";
            return null;
        }

        boolean canAdd(String symbol,String key) {
            var contract=OptionContract.parse(symbol);
            String root=contract.underlying();
            var base=positions.get(root);
            // The first position must be a filled Fresh breakout whose stop has not been hit and that is not closing.
            if(base==null || base.fill==null || base.targetId==null || base.review || base.flatten
                    || base.closeId!=null || base.stockExit || base.levelExit) return false;
            var original=OptionContract.parse(base.active.plan().symbol());
            if(!base.signal.startsWith(original.occSymbol()+"-fresh-")) return false;
            int limit=limits().symbolLimit(root);
            if(limit>1) {
                // Per-symbol stacking (live and paper): Fresh, Reversal or Continuation on a different contract, either side.
                if(stackSetup(key,symbol)==null || openSymbols().contains(symbol)) return false;
                var same=positions.values().stream().filter(p->root(p.active).equals(root)).toList();
                if(same.size()>=limit) return false;
                // The most recent position must still be in its Supertrend break and in profit at the latest mark.
                var latest=same.stream().max(java.util.Comparator.comparingLong(p->p.submitted)).orElseThrow();
                return latest.fill!=null && latest.markTime>0 && latest.mark!=null && !latest.trendBroken
                        && latest.mark.compareTo(latest.fill)>0
                        && latest.mark.compareTo(latest.fill.multiply(BigDecimal.ONE.add(limits().addMinProfit)))>=0
                        && !latest.flatten && latest.closeId==null
                        && !latest.stockExit && !latest.levelExit && !latest.review;
            }
            // Legacy paper-only add-ons: one per setup on the same side and expiry.
            var setup=addonSetup(key,symbol);
            return "PAPER".equals(mode) && limits().contract(symbol).paperFreshAddons && setup!=null
                    && !base.addedSetups.contains(setup) && original.type()==contract.type()
                    && original.expiry().equals(contract.expiry());
        }
        Set<String> openSymbols() {
            var result=new HashSet<String>();
            for(var p:positions.values()) result.add(p.active.plan().symbol());
            return result;
        }
        private static String stackSetup(String key,String symbol) {
            for(String setup:List.of("fresh","reversal","continuation"))
                if(key.startsWith(symbol+"-"+setup+"-")) return setup;
            return null;
        }

        private static String addonKey(Ticket ticket) { return root(ticket)+"#"+ticket.group(); }

        Position position(Ticket ticket) {
            var primary=positions.get(root(ticket));
            if(primary!=null && ticket.equals(primary.active)) return primary;
            return positions.get(addonKey(ticket));
        }

        Position addonParent(Position p) {
            if(p.parentGroup==null) return null;
            var base=positions.get(root(p.active));
            return base!=null && p.parentGroup.equals(base.active.group()) && base.fill!=null
                    && !base.flatten && !base.review ? base:null;
        }

        Position reserve(Ticket ticket,String key,long now) throws IOException {
            String etf=root(ticket);
            boolean addon=rootOccupied(etf);
            if(addon && !canAdd(ticket.plan().symbol(),key)) throw new FileAlreadyExistsException("Unresolved option order for "+etf);
            if(full() || !limits().contract(ticket.plan().symbol()).enabled() || !limits().symbols.contains(etf) || !affordable(ticket.plan(),ticket.contracts())
                    || trades.stream().anyMatch(t->key.equals(t.signal())) || positions.values().stream().anyMatch(t->key.equals(t.signal)))
                throw new IllegalStateException("Session risk or repeat signal");
            if(!research && limits().sizeByRisk) {
                var risk=ticket.plan().limit().subtract(ticket.plan().stop());
                if(ticket.contracts()<1 || ticket.contracts()>limits().contracts || risk.signum()<=0
                        || notional(risk,ticket.contracts()).compareTo(rules.maxDrawdown().subtract(drawdown))>0)
                    throw new IllegalStateException("Session risk or repeat signal");
            }
            Position p=new Position();
            p.active=ticket;
            p.stop=ticket.plan().stop();
            p.submitted=now;
            p.signal=key;
            if(addon) {
                var base=positions.get(etf);
                p.parentGroup=base.active.group();
                var legacy=addonSetup(key,ticket.plan().symbol());
                if(legacy!=null) base.addedSetups.add(legacy);
                positions.put(addonKey(ticket),p);
            } else positions.put(etf,p);
            return p;
        }

        void release(Position p,boolean unfilled) {
            if(!positions.remove(p.parentGroup==null?root(p.active):addonKey(p.active),p))
                throw new IllegalStateException("Unknown position");
            if(unfilled && p.parentGroup!=null) {
                var base=positions.get(root(p.active));
                if(base!=null && base.active.group().equals(p.parentGroup))
                    base.addedSetups.remove(addonSetup(p.signal,p.active.plan().symbol()));
            }
        }

        void finish(Position p,BigDecimal exit,long now,String reason) {
            release(p,exit==null);
            if(exit==null) return;
            var trade=new Trade(p.active,p.signal,p.opened,now,p.fill,exit,reason,notional(exit.subtract(p.fill),p.active.contracts()));
            trades.add(trade);
            if(positions.isEmpty()) markEquity();
            messages.add(OptionReport.exit(mode,trade,initial.add(realized())));
            entriesHalted();
        }
    }

    final State state;
    final Path directory;
    private final FileChannel channel;
    private final Path path;
    private final ObjectMapper mapper;

    OptionLedger(Path directory, LocalDate day, ObjectMapper mapper) throws IOException {
        this(directory,day,mapper,OptionLimits.DEFAULT.initial);
    }
    OptionLedger(Path directory, LocalDate day, ObjectMapper mapper, BigDecimal initial) throws IOException {
        this.directory=directory;
        this.mapper=mapper;
        Files.createDirectories(directory);
        path=directory.resolve("session.json");
        channel=FileChannel.open(directory.resolve("session.lock"),CREATE,WRITE);
        try {
            if(channel.tryLock()==null) throw new IOException("Option session busy");
            State current=new State();
            current.initial=current.peak=current.low=initial;
            if(!Files.notExists(path)) {
                var node=mapper.readTree(path.toFile());
                if(!node.has("positions")) throw new IOException("Reconcile legacy single-position journal first");
                current=mapper.readValue(path.toFile(),State.class);
                for(var e:current.positions.entrySet()) {
                    var p=e.getValue();
                    // Add-on positions are keyed by group in every mode (paper add-ons and per-symbol stacking).
                    if(!e.getKey().equals(p.parentGroup!=null?State.addonKey(p.active):root(p.active)))
                        throw new IOException("Journal identity mismatch");
                }
            }
            if(!day.toString().equals(current.date)) {
                if(!current.positions.isEmpty()) throw new IllegalStateException("Prior session requires reconciliation");
                if(current.date!=null) {
                    if(LocalDate.parse(current.date).isAfter(day)) throw new IOException("Out of order session");
                    Files.copy(path,directory.resolve(current.date+".archive"),StandardCopyOption.REPLACE_EXISTING);
                }
                State fresh=new State();
                fresh.messages=current.messages;
                fresh.initial=current.initial.add(current.realized());
                fresh.peak=fresh.low=fresh.initial;
                fresh.date=day.toString();
                current=fresh;
            }
            state=current;
        } catch(IOException|RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    void save() throws IOException {
        Path temp=path.resolveSibling("session.tmp");
        Files.write(temp,mapper.writeValueAsBytes(state),CREATE,TRUNCATE_EXISTING,WRITE,SYNC);
        Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }
    @Override public void close() throws IOException {channel.close();}
}
