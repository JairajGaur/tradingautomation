package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Predicate;

final class OptionReport {
    private static final DateTimeFormatter ET=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("America/New_York"));
    static String time(long timestamp) { return ET.format(Instant.ofEpochSecond(timestamp))+" ET"; }
    static String label(String symbol) {
        var c=com.trading.option.OptionContract.parse(symbol);
        return c.underlying()+" $"+c.strike().stripTrailingZeros().toPlainString()+" "+c.type()+" "+c.expiry();
    }
    private static String execution(OptionLedger.State state,OptionLedger.Trade trade) {
        var fill=state.externalFills.get(trade.ticket().entry());
        if(fill==null) return "";
        return "<br><em>"+escape("Full · 1 contract · "+(fill.closed()-fill.opened())+"s · Orders "
                +fill.entryOrder()+" / "+fill.exitOrder()+(fill.execution().isBlank()?"":" · Fill "+fill.execution()))+"</em>";
    }
    static String setup(String key) {
        if(key.contains("-plain-")) return "Plain Option";
        if(key.contains("-orb-")) return "Play 5 · ORB "+(key.contains("-retest-")?"retest":"continuation");
        if(key.contains("-fresh-")) return "Fresh Supertrend breakout";
        if(key.contains("-wick-")) return "Whack-a-Mole 5M";
        if(key.contains("-reversal-")) return "Reversal";
        return key.contains("-continuation-")?"Continuation":"Manual";
    }
    static String signal(String mode,OptionSignals.Signal candidate,OptionPlan plan,OptionSignals.StockTrend trend,boolean orbConfirmed) {
        String confirmation=trend==null ? (candidate.key().contains("-wick-")?"5M rejection above EMA600 | 15M exempt":"Stock M15 filter off")
                : "Stock 15M EMA9 "+trend.ema9().stripTrailingZeros().toPlainString()
                +(trend.direction()>0?" > ":" < ")+"EMA20 "+trend.ema20().stripTrailingZeros().toPlainString()
                +" | closed "+time(trend.closedAt().getEpochSecond());
        String setup=setup(candidate.key());
        return mode+" SIGNAL | "+time(candidate.bar().plusSeconds(60).getEpochSecond())
                +"\n"+label(plan.symbol())+" | "+setup+"\n"+confirmation
                +(orbConfirmed?"\nStock ORB confirmed":"")+"\nLimit $"+plan.limit()
                +" | Target $"+plan.target()+" | Stop $"+plan.stop()+"\nSignal only. No fill confirmed.";
    }
    static String protection(OptionLedger.Position p,BigDecimal old,BigDecimal price,long millis) {
        return "PAPER PROTECT | "+time(millis/1000)+"\n"+label(p.active.plan().symbol())
                +"\nLast $"+price+" | Entry $"+p.fill+"\nStop $"+old+" → $"+p.stop
                +" | Target $"+p.active.plan().target();
    }
    static String entry(String mode,OptionLedger.Position p) {
        var plan=p.active.plan();
        return mode+" ENTRY | "+time(p.opened)+"\nBUY 1 "+label(plan.symbol())+" @ $"+p.fill
                +"\nTarget $"+plan.target()+" | Option stop $"+p.stop+"\n"+setup(p.signal)
                +(p.stockStop==null?"":"\nStock M1 close "
                  +(com.trading.option.OptionContract.parse(plan.symbol()).type()==com.trading.option.OptionContract.Type.CALL
                    ?"below":"above")+" $"+p.stockStop+" triggers exit (option ST flip "+time(p.stockReference)+")");
    }
    static String exit(String mode,OptionLedger.Trade t,BigDecimal balance) {
        return mode+" EXIT | "+time(t.closed())+"\nSELL 1 "+label(t.ticket().plan().symbol())+" @ $"+t.exit()
                +" | "+t.reason()+" | "+setup(t.signal())+"\nEntry $"+t.entry()+" | Gross P&L $"+t.pnl()+" | Balance $"+balance;
    }

    static String render(List<OptionLedger.State> days) {
        var first=days.get(0);
        var last=days.get(days.size()-1);
        var trades=days.stream().flatMap(d->d.trades.stream()).toList();
        long wins=trades.stream().filter(t->t.pnl().signum()>0).count();
        var peak=first.initial;
        var dd=BigDecimal.ZERO;
        var out=new StringBuilder("# "+first.mode+" options | "+first.date+" to "+last.date+"\n\n");
        for(var d:days) {
            dd=dd.max(d.drawdown).max(peak.subtract(d.low));
            peak=peak.max(d.peak);
            out.append(d.date+" | scans "+d.checks+" | data gaps "+d.gaps+" | open "+d.positions.keySet()
                    +" | gross $"+d.realized()+(d.drawdownHalt?" | Daily drawdown halt":"")+"\n\n");
        }
        var end=last.initial.add(last.realized());
        out.append("Start $"+first.initial+" | Realized balance $"+end+" | Gross P&L $"+end.subtract(first.initial)
                +" | Max sampled drawdown $"+dd+" | Trades "+trades.size()+" | Win rate "
                +(trades.isEmpty()?"N/A":String.format(Locale.ROOT,"%.1f%%",100.0*wins/trades.size()))+"\n\n");
        var roots=new java.util.LinkedHashSet<>(last.limits().symbols);
        for(var trade:trades) roots.add(OptionLedger.root(trade.ticket()));
        for(var etf:roots) {
            var group=trades.stream().filter(t->etf.equals(OptionLedger.root(t.ticket()))).toList();
            out.append(etf+" | "+group.size()+" trades | $"+group.stream().map(OptionLedger.Trade::pnl)
                    .reduce(BigDecimal.ZERO,BigDecimal::add)+"\n\n");
        }
        out.append("One contract per trade. Excludes fees. Times reflect fill confirmation.\n\n")
                .append("|Contract|Signal|Opened|Entry|Closed|Exit|Exit minus entry|Reason|Gross P&L|\n|---|---|---|---|---|---|---|---|---|\n");
        for(var t:trades) out.append("|"+t.ticket().plan().symbol()+"|"+t.signal()+"|"+time(t.opened())+"|$"
                +t.entry()+"|"+time(t.closed())+"|$"+t.exit()+"|"+dollars(t.exit().subtract(t.entry()))+"|"+t.reason()+"|$"+t.pnl()+"|\n");
        return out.toString();
    }

    static String escape(String text) {
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");
    }
    static String dollars(BigDecimal value) {
        return (value.signum()<0?"−$":"$")+value.abs().setScale(2,RoundingMode.HALF_UP);
    }
    static String html(OptionLedger.State s) {
        var out=new StringBuilder("""
            <!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Options journal</title><style>
            *{box-sizing:border-box}body{background:#f2f5f6;color:#162f40;font:15px/1.55 system-ui;margin:0}
            main{max-width:1180px;margin:5vh auto;padding:20px}header{background:#123247;color:white;border-radius:16px;padding:30px}
            h1{font-size:clamp(27px,4vw,44px);line-height:1.1;margin:12px 0}small{color:#8ee1d2;letter-spacing:2px;font-weight:700}
            .report-metrics{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(145px,100%),1fr));gap:12px;margin:18px 0 32px}
            .report-metrics article,.report-table{background:white;border:1px solid #dce5e8;border-radius:12px;min-width:0}.report-table{overflow-x:auto}.report-metrics article{padding:17px;overflow-wrap:anywhere}
            b{display:block;font-size:23px}.loss{color:#af3544}.gain{color:#007668}table{width:100%;border-collapse:collapse;font-variant-numeric:tabular-nums}
            td,th{text-align:left;padding:14px;white-space:nowrap;border-bottom:1px solid #e3eaed}th{background:#e7eef0;font-size:13px}
            p{color:#506877}tr:hover{background:#f5fbfb}h2{font-size:20px}em{font-style:normal;color:#587182;font-size:13px}
            </style><main><header><small>OPTIONS JOURNAL &nbsp; / &nbsp;
            """);
        var count=s.trades.size();
        long wins=s.trades.stream().filter(t->t.pnl().signum()>0).count();
        out.append(escape(String.valueOf(s.mode))).append("</small><h1>").append(escape(s.date))
            .append("</h1>Opening balance ").append(dollars(s.initial)).append(" &nbsp; · &nbsp; Open positions ")
            .append(s.positions.size()).append(s.drawdownHalt?" &nbsp; · &nbsp; Daily drawdown halt":"").append(s.profitHalt?" &nbsp; · &nbsp; Profit halt reached":"").append(s.targetHalt?" &nbsp; · &nbsp; Target halt reached":"")
            .append("</header><section class='report-metrics'><article>Gross P&amp;L<b class='").append(s.realized().signum()<0?"loss":"gain")
            .append("'>").append(dollars(s.realized())).append("</b></article><article>Realized balance<b>")
            .append(dollars(s.initial.add(s.realized()))).append("</b></article><article>Closed trades<b>").append(count)
            .append("</b></article><article>Win rate<b>").append(count==0?"—":String.format(Locale.ROOT,"%.1f%%",wins*100.0/count))
            .append("</b></article><article>Max drawdown<b>").append(dollars(s.drawdown))
            .append("</b></article></section><h2>Closed trades</h2><div class='report-table'><table><thead><tr>");
        for(String col:List.of("Contract","Setup","Entry ET","Exit ET","Exit minus entry","Exit reason","Gross P&L"))
            out.append("<th>").append(escape(col)).append("</th>");
        out.append("</tr></thead><tbody>");
        if(count==0) out.append("<tr><td colspan='7'>No closed trades</td></tr>");
        for(var t:s.trades) out.append("<tr><td>").append(escape(label(t.ticket().plan().symbol())))
            .append("</td><td>").append(escape(setup(t.signal()))).append("</td><td>").append(dollars(t.entry()))
            .append("<br><em>").append(time(t.opened()).substring(11)).append("</em></td><td>").append(dollars(t.exit()))
            .append("<br><em>").append(time(t.closed()).substring(11)).append("</em></td><td>").append(dollars(t.exit().subtract(t.entry())))
            .append("</td><td>").append(escape(t.reason())).append(execution(s,t))
            .append("</td><td class='").append(t.pnl().signum()<0?"loss":"gain").append("'>").append(dollars(t.pnl())).append("</td></tr>");
        return out.append("</tbody></table></div><p>One contract per trade. Results exclude fees. Drawdown uses sampled equity. Saved session snapshot.</p></main></html>").toString();
    }

    static void write(Path path,String text) throws IOException {
        var temp=path.resolveSibling(path.getFileName()+".tmp");
        Files.writeString(temp,text);
        Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }

    static void publish(OptionLedger book,Predicate<String> send) throws IOException {
        var s=book.state;
        book.save();
        while(!s.messages.isEmpty() && send.test(s.messages.get(0))) {
            s.messages.remove(0);
            book.save();
        }
    }

    // Explicit offline exports only. Polling and Telegram delivery never generate files.
    static void export(OptionLedger book,ObjectMapper mapper,boolean cumulative) throws IOException {
        var s=book.state;
        write(book.directory.resolve(s.date+".md"),render(List.of(s)));
        write(book.directory.resolve(s.date+".html"),html(s));
        if(cumulative) {
            var days=new ArrayList<OptionLedger.State>();
            try(var files=Files.list(book.directory)) {
                for(var path:files.filter(p->p.toString().endsWith(".archive")).sorted().toList())
                    days.add(mapper.readValue(path.toFile(),OptionLedger.State.class));
            }
            days.add(s);
            write(book.directory.resolve("final.md"),render(days));
        }
    }
}
