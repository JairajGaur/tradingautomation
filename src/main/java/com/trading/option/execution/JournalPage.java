package com.trading.option.execution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static com.trading.option.execution.OptionReport.*;

final class JournalPage {
    static String empty(String mode,String message) {
        var state=new OptionLedger.State();
        state.date=message;
        state.mode=mode;
        String html=html(state);
        return html.substring(0,html.indexOf("</h1>"))+"</h1></header></main></html>";
    }

    static String render(OptionLedger.State state,Instant saved) {
        String html=html(state);
        var rows=new StringBuilder("<h2>Open and pending</h2><div class='report-table'><table><thead><tr>");
        for(var title:List.of("Contract","Status","Entry","Last mark","Stop","Target","Unrealized"))
            rows.append("<th>").append(title).append("</th>");
        rows.append("</tr></thead><tbody>");
        if(state.positions.isEmpty()) rows.append("<tr><td colspan='7'>No open or pending positions</td></tr>");
        for(var p:state.positions.values()) {
            var plan=p.active.plan();
            var mark=p.riskPrice();
            var status=p.review?"Reconciliation pending":p.flatten?"Closing":p.fill==null?"Pending":p.pendingStop!=null?"Stop update pending":"Open";
            var unrealized=p.fill==null || mark==null?"—":dollars(OptionLedger.notional(mark.subtract(p.fill),p.active.contracts()));
            rows.append("<tr>");
            for(var cell:List.of(label(plan.symbol()),status,p.fill==null?"Limit "+dollars(plan.limit()):dollars(p.fill),
                    mark==null?"—":dollars(mark),p.stop==null?"—":dollars(p.stop),dollars(plan.target()),unrealized))
                rows.append("<td>").append(escape(cell)).append("</td>");
            rows.append("</tr>");
        }
        rows.append("</tbody></table></div>");
        String prior=LocalDate.now(ZoneId.of("America/New_York")).toString().equals(state.date)?"":"Earlier session · ";
        String stamp="<p>"+prior+"Journal saved "+time(saved.getEpochSecond())
                +" · Local records only · Refresh to reload"+(state.entryLimitHalt?" · Entry limit reached":"")+"</p>";
        return html.replace("</header>","</header>"+stamp).replace("<h2>Closed trades",rows+"<h2>Closed trades")
                .replace("Saved session snapshot.","");
    }

    static String decorate(String html,String mode,JournalSettings.View view,NotificationControl.View notifView,String nonce) throws IOException {
        String nav="<nav><strong>Options desk</strong><a href='?report=live'>Live report</a>"
                +(mode.equals("LIVE")?"":"<a href='?report=active'>"+escape(mode)+" report</a>")
                +"<a href='http://127.0.0.1:8765/playbook' target='_blank' rel='noopener noreferrer'>Playbook</a>"
                +"<a href='http://127.0.0.1:8765/' target='_blank' rel='noopener noreferrer'>Chart</a>"
                +"<a href='http://127.0.0.1:8765/?mode=replay' target='_blank' rel='noopener noreferrer'>Candle replay</a>"
                +"<button type='button' id='refresh'>Refresh</button></nav>";
        String editor="";
        if(view!=null) {
            var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
            String data=mapper.writeValueAsString(view)
                    .replace("<","\\u003c").replace(">","\\u003e").replace("&","\\u0026");
            String notifData=notifView!=null
                    ? mapper.writeValueAsString(notifView)
                            .replace("<","\\u003c").replace(">","\\u003e").replace("&","\\u0026")
                    : "null";
            editor=resource("editor.html").replace("{{mode}}",escape(mode))
                    .replace("{{nonce}}",nonce).replace("{{data}}",data)
                    .replace("{{notifData}}",notifData);
        } else nav=nav.replace("<button type='button' id='refresh'>Refresh</button>","");
        return html.replace("</style>",resource("journal.css")+"</style>").replace("<main>","<main>"+nav)
                .replace("</header>","</header>"+editor);
    }
    private static String resource(String name) throws IOException {
        try(var stream=JournalPage.class.getResourceAsStream("/options/"+name)) {
            return new String(Objects.requireNonNull(stream).readAllBytes(),StandardCharsets.UTF_8);
        }
    }
}
