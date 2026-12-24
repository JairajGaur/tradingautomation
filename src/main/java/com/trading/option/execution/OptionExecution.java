package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.config.AppProperties;
import com.trading.option.OptionBarDataManager;
import com.trading.option.OptionContractService;
import com.trading.service.MarketDataService;
import com.trading.service.MarketHoursGuard;
import com.trading.service.RiskManager;
import com.trading.webull.WebullApiProperties;
import com.trading.webull.WebullV3Client;
import com.trading.option.execution.OptionBroker.Ticket;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.List;

/** Shared manual and scheduled execution gates. No stock order delegation. */
final class OptionExecution extends OptionEngine {
    enum Routing { PREVIEW, SANDBOX, LIVE }

    @ConfigurationProperties("app.option-execution")
    record Settings(Routing routing, String token, LocalTime sessionClose,
                    boolean liveConfirmed, boolean stopReplaceEnabled, Path journal) {
        @Override public String toString() { return "Option execution settings (redacted)"; }
    }

    private final Settings cfg;
    private volatile OptionAutomation automation=OptionAutomation.OFF;

    void configure(OptionAutomation settings) { automation=settings; }
    private final WebullApiProperties api;
    private final AppProperties app;
    private final WebullV3Client client;
    private final MarketHoursGuard hours;
    private final RiskManager risk;
    private final ObjectMapper mapper;

    OptionExecution(Settings cfg, WebullApiProperties api, AppProperties app, WebullV3Client client,
                    OptionContractService contracts, MarketDataService stocks, OptionBarDataManager premiums,
                    MarketHoursGuard hours, RiskManager risk, ObjectMapper mapper, Clock clock) {
        super(clock,new OptionMarketData(stocks,premiums,contracts,client));
        this.cfg = cfg;
        this.api = api;
        this.app = app;
        this.client = client;
        this.hours = hours;
        this.risk = risk;
        this.mapper = mapper;
    }

    private String account() {
        boolean live = cfg.routing() == Routing.LIVE;
        require(live || cfg.routing() == Routing.SANDBOX);
        require(live == app.isLiveMode());
        require((live ? "api.webull.com" : "api.sandbox.webull.com").equals(api.resolvedApiHost()));
        String id = api.api().accountId();
        require(id != null && id.matches("[a-zA-Z0-9_-]+") && id.equals(client.resolveAccountId()));
        require(cfg.journal() != null && cfg.journal().isAbsolute());
        return id;
    }

    void arm(boolean entry) {
        require(cfg.routing() != Routing.LIVE || (cfg.liveConfirmed() && automation.liveEnabled()
                && automation.sandboxVerified() && automation.enabled() && automation.liquidationEnabled()
                && (!entry || (!app.engine().tradingEnabled() && cfg.stopReplaceEnabled()
                && automation.trailingEnabled()))));
        require(regular(clock.instant()));
        LocalTime close = cfg.sessionClose();
        require(LocalTime.of(16,0).equals(close) || LocalTime.of(13,0).equals(close));
        LocalTime time = LocalTime.now(clock);
        require(time.isBefore(close));
        if (entry) {
            require(!risk.isTradingHalted() && !halted());
            require(window());
        }
    }

    @Override boolean regular(Instant time) {
        return hours.isRegularHours(time) && super.regular(time);
    }
    @Override boolean stopped() { return halted() || risk.isTradingHalted(); }
    @Override LocalTime closeTime() {
        var close=exchangeClose(LocalDate.now(clock));
        return cfg.sessionClose().isBefore(close)?cfg.sessionClose():close;
    }
    @Override BigDecimal entryFunds() {
        var balance=client.fetchBalance(account());
        require(balance.valid() && balance.buyingPower()!=null && balance.netLiquidationValue()!=null);
        return balance.buyingPower();
    }
    @Override void authorize(OptionPlan plan,int contracts) {
        var id=account();
        var balance=client.fetchBalance(id);
        require(balance.valid() && balance.buyingPower()!=null && balance.netLiquidationValue()!=null);
        risk.evaluateDrawdown(balance.netLiquidationValue());
        require(risk.canAfford(balance.buyingPower(),100*contracts,plan.limit()));
    }

    private Path directory(String account) {
        return journalDirectory(cfg.journal(),cfg.routing(),account);
    }
    static Path journalDirectory(Path base,Routing route,String account) {
        String namespace = java.util.UUID.nameUUIDFromBytes((route+"|"+account)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        return base.resolve(namespace);
    }

    static Path pauseFile(Path directory) { return directory.resolve("LIVE_ENTRIES_PAUSED"); }

    private boolean paused(String id) {
        return cfg.routing()==Routing.LIVE && !Files.notExists(pauseFile(directory(id)));
    }

    private OptionLedger ledger(String id) throws IOException {
        var day=LocalDate.now(clock);
        var dir=directory(id);
        if(!Files.notExists(dir)) {
            try(var legacy=Files.newDirectoryStream(dir,day+"-*.json")) {
                require(!legacy.iterator().hasNext());
            }
        }
        var book=new OptionLedger(dir,day,mapper,rules.limits().initial);
        book.state.entriesPaused=paused(id);
        book.state.mode=cfg.routing().name();
        book.state.configure(rules,closeTime());
        return book;
    }

    private boolean halted() {
        return !Files.notExists(cfg.journal().resolve("HALT"));
    }

    void halt() throws IOException {
        require(cfg.journal()!=null && cfg.journal().isAbsolute());
        Files.createDirectories(cfg.journal());
        Files.writeString(cfg.journal().resolve("HALT"),"Options stopped at "+clock.instant(),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC);
    }

    synchronized Ticket submit(String symbol, BigDecimal limit) throws IOException {
        require(rules.limits().contract(symbol).enabled());
        if(cfg.routing()==Routing.LIVE) require(!paused(api.api().accountId()));
        var id=account();
        arm(true);
        try (var book=ledger(id)) {
            cache.clear(); clearChains();
            return enter(new WebullOptionOrders(client,id,book.state::openSymbols),book,symbol,limit,"manual-"+symbol+"-"+lastBar(),lastBar());
        }
    }

    private OptionLedger.Position slot(OptionLedger book,String symbol) {
        var p=book.state.positions.values().stream().filter(x->x.active.plan().symbol().equals(symbol)).findFirst().orElse(null);
        require(p!=null);
        return p;
    }

    private Ticket active(OptionLedger book,String symbol) {
        var t=slot(book,symbol).active;
        require(t!=null && t.plan().symbol().equals(symbol));
        return t;
    }

    record Status(Ticket ticket, WebullOptionOrders.Snapshot orders) {}
    synchronized Status status(String symbol) throws IOException {
        var id=account();
        try (var book=ledger(id)) {
            var t=active(book,symbol);
            return new Status(t,new WebullOptionOrders(client,id,book.state::openSymbols).snapshot(t));
        }
    }

    synchronized void cancel(String symbol) throws IOException {
        var id=account();
        arm(false);
        try (var book=ledger(id)) {
            var t=active(book,symbol);
            var broker=new WebullOptionOrders(client,id,book.state::openSymbols);
            var entry=broker.read(t,t.entry());
            require(entry.working() && "MASTER".equals(entry.role()) && slot(book,symbol).cancellations.add(t.entry()));
            book.save();
            broker.cancelPending(t);
        }
    }

    synchronized WebullOptionOrders.Snapshot tighten(String symbol) throws IOException {
        var id=account();
        arm(false);
        require(cfg.stopReplaceEnabled() && !halted());
        try (var book=ledger(id)) {
            var t=active(book,symbol);
            require(!slot(book,symbol).review && !slot(book,symbol).flatten && slot(book,symbol).pendingStop==null);
            var last=lastBar();
            cache.clear(); clearChains();
            var next=nextStop(slot(book,symbol),last);
            require(cache.get(symbol).stream().anyMatch(c->last.equals(c.timestamp()) && c.close().compareTo(next)>0));
            require(last.equals(lastBar()));
            var broker=new WebullOptionOrders(client,id,book.state::openSymbols);
            if(rules.limits().reconcileExternal) require(broker.held(t)==t.contracts());
            var before=broker.snapshot(t);
            broker.check(t,before);
            require(next.compareTo(before.stop().price())>0 && next.compareTo(t.plan().target())<0);
            require(slot(book,symbol).targetId==null || slot(book,symbol).targetId.equals(before.target().id()));
            slot(book,symbol).targetId=before.target().id();
            slot(book,symbol).pendingStop=next;
            book.save();
            var after=broker.tighten(t,next,slot(book,symbol).targetId);
            require(slot(book,symbol).targetId.equals(after.target().id()));
            slot(book,symbol).stop=next;
            slot(book,symbol).pendingStop=null;
            book.save();
            return after;
        }
    }

    record Slot(String symbol, BigDecimal stop, BigDecimal target, boolean flattening,
                BigDecimal pendingStop, String closingId) {}
    record Summary(Routing routing, boolean monitor, boolean halted, int closed, BigDecimal realized,
                   String active, boolean flattening, BigDecimal unconfirmedStop, String closingId,
                   boolean drawdownHalt, BigDecimal dailyDrawdown, BigDecimal drawdownLimit,
                   java.util.Map<String,Slot> positions) {}

    synchronized Summary summary() throws IOException {
        try (var book=ledger(account())) {
            var s=book.state;
            var slots=new java.util.TreeMap<String,Slot>();
            s.positions.forEach((root,p)->slots.put(root,new Slot(p.active.plan().symbol(),p.stop,
                    p.active.plan().target(),p.flatten,p.pendingStop,p.closeId)));
            var only=slots.size()==1?slots.firstEntry().getValue():null;
            return new Summary(cfg.routing(),automation.enabled(),stopped() || s.entriesHalted(),s.trades.size(),
                    s.realized(),only==null?null:only.symbol(),slots.values().stream().anyMatch(Slot::flattening),
                    only==null?null:only.pendingStop(),only==null?null:only.closingId(),s.drawdownHalt,s.drawdown,rules.maxDrawdown(),slots);
        }
    }

    java.util.function.Predicate<String> deliver=message->false;
    synchronized void poll() throws IOException {
        if (!automation.enabled()
                || !regular(clock.instant()) || cfg.routing()==Routing.PREVIEW) return;
        var id=account();
        arm(false);
        try (var book=ledger(id)) {
            boolean trail=cfg.stopReplaceEnabled() && automation.trailingEnabled();
            try {
                cycle(book,new WebullOptionOrders(client,id,book.state::openSymbols),automation.entriesEnabled(),trail,automation.liquidationEnabled());
            } finally {
                OptionReport.publish(book,deliver);
            }
        }
    }
}
