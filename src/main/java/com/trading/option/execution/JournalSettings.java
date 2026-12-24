package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Only strategy fields can be overridden. The active account and execution route are immutable. */
final class JournalSettings {
    static final List<String> BASE=List.of(
        "range-gate","range-minutes","confirmation-minutes","st-levels","st-exits","st-frames","min-reward-risk","external-closures",
        "symbols","next-day-eligible","setups","max-otm","itm-strikes",
        "paper-guardrails","initial-balance","max-positions","max-positions-per-symbol","add-min-profit-pct","daily-profit-goal","daily-max-drawdown",
        "stop-after-target","size-by-risk",
        "daily-trade-limit","daily-loss-limit","max-consecutive-losses",
        "entry-start","roll-time","entry-end","exit-time","max-hold-minutes","entry-timeout-seconds","research-exit-minutes",
        "min-premium","max-premium","target-pct","stop-buffer-pct","protection-steps","fresh-stock-stop",
        "min-stock-adx","require-new-flip-after-loss",
        "auto-distance","max-entry-gap-pct","skip-gap-pct","max-quote-age-ms",
        "min-active-bars","min-volume-15m","min-volume-1m","min-relative-volume","volume-filter","contracts");
    static final List<String> KEYS=DirectionRules.keys(BASE);
    static final Set<String> LEGACY=Set.of("call-protection-steps","put-protection-steps");
    record Update(String revision,Map<String,String> changes,boolean reset) {}
    private final Map<String,String> baseline=new LinkedHashMap<>();
    private final ObjectMapper json=new ObjectMapper();
    private final Path file,pause,paperPause;
    private final OptionEngine engine;
    private final OptionSessionPolicy policy;
    private String revision=UUID.randomUUID().toString();
    private Map<String,String> current;

    JournalSettings(Environment env,Path directory,OptionEngine engine,OptionSessionPolicy policy) throws IOException {
        this.engine=engine;
        this.policy=policy;
        var paper=Path.of(env.getProperty("app.option-execution.paper-journal",""));
        paperPause=paper.isAbsolute()?PaperMain.pauseFile(paper):null;
        pause=engine instanceof OptionExecution && "LIVE".equalsIgnoreCase(env.getProperty("app.option-execution.routing"))
                ? OptionExecution.pauseFile(directory) : null;
        file=directory.resolve("strategy-overrides.json");
        for(var key:KEYS) baseline.put(key,BASE.contains(key)
                ? env.getRequiredProperty("app.option-execution."+key) : "inherit");
        var values=new LinkedHashMap<>(baseline);
        if(!Files.notExists(file)) {
            var node=json.readTree(Files.readAllBytes(file));
            if(node==null || !node.isObject()) throw new IOException("Invalid journal settings");
            node.fields().forEachRemaining(e->{
                if((!KEYS.contains(e.getKey()) && !LEGACY.contains(e.getKey())) || !e.getValue().isTextual())
                    throw new IllegalArgumentException("Unexpected journal field");
                values.put(e.getKey(),e.getValue().textValue());
            });
        }
        inheritProtection(values);
        LEGACY.forEach(values::remove);
        install(values,validate(values));
    }
    private void inheritProtection(Map<String,String> values) {
        String shared=values.get("protection-steps"), call=values.get("call-protection-steps"), put=values.get("put-protection-steps");
        if(shared!=null && !shared.equals(baseline.get("protection-steps"))) return;
        if(call!=null && put!=null && !call.equals(put)) throw new IllegalArgumentException("protection-steps");
        if(call!=null) values.put("protection-steps",call);
        else if(put!=null) values.put("protection-steps",put);
    }
    private static OptionEngine.Rules validate(Map<String,String> values) {
        for(var key:List.of("daily-profit-goal","daily-max-drawdown"))
            if(!values.get(key).matches("[0-9]{1,9}([.][0-9]{1,2})?")) throw new IllegalArgumentException(key);
        for(var key:List.of("entry-start","roll-time","entry-end","exit-time"))
            if(!values.get(key).matches("[0-9]{2}:[0-9]{2}")) throw new IllegalArgumentException(key);
        return OptionEngine.Rules.from(values::get);
    }
    private void install(Map<String,String> values,OptionEngine.Rules rules) {
        current=Map.copyOf(values);
        engine.rules=rules;
        policy.update(rules);
        revision=UUID.randomUUID().toString();
    }
    record View(String revision,Map<String,String> values,boolean overridden,Boolean liveEntries,Boolean paperEntries,Map<String,String> defaults,Map<String,String> scan) {}
    synchronized View view() { return new View(revision,current,!current.equals(baseline),pause==null?null:Files.notExists(pause),
            paperPause==null?null:Files.notExists(paperPause),DirectionRules.DEFAULTS,engine.lastScan); }

    record Switch(String revision, Boolean enabled, String confirmation) {}
    synchronized void switchEntries(Switch request) throws IOException {
        switchEntries(request,pause,true);
    }
    synchronized void switchPaper(Switch request) throws IOException {
        switchEntries(request,paperPause,false);
    }
    private void switchEntries(Switch request,Path marker,boolean live) throws IOException {
        if(marker==null || !revision.equals(request.revision())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if(request.enabled()==null || (live && request.enabled() && !"ENABLE LIVE".equals(request.confirmation())))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        synchronized(engine) {
            if(request.enabled()) Files.deleteIfExists(marker);
            else {
                Files.createDirectories(marker.getParent());
                OptionReport.write(marker,"Options entries paused by journal");
            }
            revision=UUID.randomUUID().toString();
        }
    }

    synchronized void save(Update update) throws IOException {
        if(!revision.equals(update.revision())) throw new ResponseStatusException(HttpStatus.CONFLICT);
        var changes=update.changes();
        if(changes==null || !KEYS.containsAll(changes.keySet()) || (update.reset() && !changes.isEmpty()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var next=new LinkedHashMap<>(update.reset()?baseline:current);
        changes.forEach((k,v)->{
            if(v==null || v.length()>2048) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            next.put(k,v.trim());
        });
        OptionEngine.Rules rules;
        try { rules=validate(next); }
        catch(RuntimeException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
        var overrides=new TreeMap<>(next);
        overrides.entrySet().removeIf(e->e.getValue().equals(baseline.get(e.getKey())));
        // Serialize with manual requests and the complete scheduled cycle. Never edit an order here.
        synchronized(engine) {
            Files.createDirectories(file.getParent());
            OptionReport.write(file,json.writeValueAsString(overrides));
            install(next,rules);
        }
    }
}
