package com.trading.option.execution;

import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.*;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Read the active journal once per offline run. No application context, broker or settings writes. */
final class ReplaySettings {
    private static final String PREFIX="app.option-execution.";
    private ReplaySettings() {}

    static StandardEnvironment environment(Path dotEnv) throws IOException {
        var env=new StandardEnvironment();
        var sources=env.getPropertySources();
        var local=new HashMap<String,Object>();
        if(!Files.notExists(dotEnv)) {
            for(String line:Files.readAllLines(dotEnv)) {
                var parts=line.strip().replaceFirst("^export\\s+","").split("=",2);
                if(parts.length!=2 || !parts[0].matches("OPTIONS_[A-Z0-9_]+|WEBULL_ACCOUNT_ID|APP_OPTIONEXECUTION_[A-Z0-9_]+")) continue;
                var value=parts[1].strip().replaceFirst("\\s+#.*$","");
                if(value.length()>=2 && (value.startsWith("\"") && value.endsWith("\"")
                        || value.startsWith("'") && value.endsWith("'"))) value=value.substring(1,value.length()-1);
                local.put(parts[0],value);
            }
        }
        sources.addLast(new SystemEnvironmentPropertySource("localReplay",local));
        new YamlPropertySourceLoader().load("application",new ClassPathResource("application.yml"))
                .forEach(sources::addLast);
        ConfigurationPropertySources.attach(env);
        return env;
    }

    static Path directory(Environment env) {
        boolean broker=env.getRequiredProperty(PREFIX+"enabled",Boolean.class);
        var root=Path.of(env.getRequiredProperty(PREFIX+(broker?"journal":"paper-journal")));
        if(!root.isAbsolute()) throw new IllegalStateException("Active journal needs an absolute path");
        if(!broker) return root;
        var route=OptionExecution.Routing.valueOf(env.getRequiredProperty(PREFIX+"routing").toUpperCase(Locale.ROOT));
        var account=env.getRequiredProperty("broker.webull.api.account-id");
        if(route==OptionExecution.Routing.PREVIEW || !account.matches("[a-zA-Z0-9_-]+"))
            throw new IllegalStateException("No configured active account journal");
        return OptionExecution.journalDirectory(root,route,account);
    }

    static void apply(Environment env,PaperMain simulator) throws IOException {
        apply(env,simulator,"standard");
    }

    static void apply(Environment env,PaperMain simulator,String profile) throws IOException {
        Path source=directory(env);
        var policy=new OptionSessionPolicy(env,null);
        // The same loader and schema as the journal editor. Only the temporary engine is updated.
        var snapshot=new JournalSettings(env,source,simulator,policy).view();
        var values=new HashMap<>(snapshot.values());
        switch(profile) {
            case "standard" -> {
                values.put("initial-balance","500");
                for(String prefix:List.of("","call-","put-")) {
                    values.put(prefix+"max-otm","10");
                    values.put(prefix+"min-premium","0.01");
                    values.put(prefix+"max-premium","999999999");
                }
            }
            case "baseline","directional" -> {
                values.put("initial-balance","1000");
                if(profile.equals("directional")) {
                    values.put("call-mode","stock");
                    values.put("call-setups","fresh,reversal,continuation");
                    values.put("call-orb-gate","true");
                    values.put("put-mode","plain");
                }
            }
            case "directional-fixed","directional-trailing" -> {
                values.put("initial-balance","1000");
                var sourceLimits=simulator.rules.limits();
                var method=env.getProperty("ARCHIVE_PAPER_CONTINUATION_METHOD","opening");
                boolean custom=Boolean.parseBoolean(env.getProperty("ARCHIVE_PAPER_CUSTOM_SETUP","false"));
                for(String side:List.of("call","put")) {
                    var saved=side.equals("call")?sourceLimits.call:sourceLimits.put;
                    String prefix=side+"-";
                    values.put(prefix+"mode","custom");
                    values.put(prefix+"setups","fresh,reversal,continuation"+(saved.setups.contains("wick")?",wick":""));
                    for(String filter:List.of("orb-gate","stock-ema","stock-break","stock-trend"))
                        values.put(prefix+filter,"false");
                    values.put(prefix+"max-otm","10");
                    values.put(prefix+"continuation-stock-gate","true");
                    values.put(prefix+"continuation-method",method);
                    values.put(prefix+"continuation-st-anchor","either");
                    values.put(prefix+"continuation-establish-minutes","15");
                    values.put(prefix+"continuation-frames","3,5,15,30,60");
                    values.put(prefix+"continuation-min-agree","0");
                    values.put(prefix+"continuation-st-period","7");
                    values.put(prefix+"continuation-st-factor","2");
                    values.put(prefix+"continuation-st-slope",String.valueOf(method.equals("opening")));
                    values.put(prefix+"continuation-max-pullback-pct","30");
                    values.put(prefix+"continuation-min-stock-adx","0");
                    values.put(prefix+"continuation-price-structure",String.valueOf(custom));
                    values.put(prefix+"continuation-swing-width","2");
                    values.put(prefix+"continuation-swing-lookback","30");
                    values.put(prefix+"option-strong-confirmation",String.valueOf(custom));
                    values.put(prefix+"option-min-body-pct","0");
                    values.put(prefix+"option-flip-stop",String.valueOf(custom));
                    values.put(prefix+"option-max-initial-risk-pct",custom?"20":"0");
                    values.put(prefix+"paper-fresh-addons",String.valueOf(custom));
                    values.put(prefix+"reversal-reentry-after-stop",env.getProperty("ARCHIVE_PAPER_REVERSAL_REENTRY","false"));
                    values.put(prefix+"reversal-intraday-wick-pullback",env.getProperty("ARCHIVE_PAPER_INTRADAY_REVERSAL","false"));
                    values.put(prefix+"reversal-intraday-start",env.getProperty("ARCHIVE_PAPER_INTRADAY_REVERSAL_START","09:45"));
                    values.put(prefix+"fresh-cross-separation-minutes",env.getProperty("ARCHIVE_PAPER_FRESH_CROSS_MINUTES","3"));
                    values.put(prefix+"reversal-cross-separation-minutes",env.getProperty("ARCHIVE_PAPER_REVERSAL_CROSS_MINUTES","5"));
                    values.put(prefix+"stock-m1-crossover-confirmation",env.getProperty("ARCHIVE_PAPER_STOCK_M1_CONFIRMATION","false"));
                    values.put(prefix+"stock-m1-reversal-no-retest",env.getProperty("ARCHIVE_PAPER_STOCK_M1_NO_RETEST","false"));
                    values.put(prefix+"stock-m1-swing-width","2");
                    values.put(prefix+"stock-m1-swing-lookback","30");
                    values.put(prefix+"target-pct","50");
                    values.put(prefix+"protection-steps","20/0,30/10,40/20");
                }
            }
            case "journal" -> {
                // The active journal's saved values, unchanged. Live broker mode never takes paper-only add-ons.
                for(String prefix:List.of("","call-","put-")) values.put(prefix+"paper-fresh-addons","false");
                // Optional what-if overrides: REPLAY_SET="key=value;key=value" using journal keys.
                var overrides=System.getenv("REPLAY_SET");
                if(overrides!=null && !overrides.isBlank()) for(String item:overrides.split(";")) {
                    if(item.isBlank()) continue;
                    int at=item.indexOf('=');
                    String key=at<0?"":item.substring(0,at).trim();
                    if(at<1 || !JournalSettings.KEYS.contains(key))
                        throw new IllegalArgumentException("Unknown journal key in REPLAY_SET: "+item.trim());
                    values.put(key,item.substring(at+1).trim());
                }
            }
            default -> throw new IllegalArgumentException("Unknown comparison profile");
        }
        var replaySymbols=env.getProperty("ARCHIVE_PAPER_SYMBOLS");
        if(replaySymbols!=null) values.put("symbols",replaySymbols);
        // Broker journals enforce guardrails even when the paper-only checkbox is off.
        var effective=policy.policy();
        boolean guarded=profile.equals("standard")?"GUARDED".equals(effective.get("policy"))
                :!profile.startsWith("directional-") && !"false".equalsIgnoreCase(System.getenv("ARCHIVE_PAPER_GUARDRAILS"));
        values.put("paper-guardrails",String.valueOf(guarded));
        System.out.println("Isolated replay guardrails="+guarded);
        simulator.rules=OptionEngine.Rules.from(values::get);
        simulator.ema20Entry=env.getRequiredProperty(PREFIX+"enabled",Boolean.class)
                ?env.getRequiredProperty(PREFIX+"ema20-entry",Boolean.class)
                :Files.isRegularFile(source.resolve("EMA20_ENTRY"));
        System.out.printf("Journal mode=%s policy=%s savedOverrides=%s settings=%d%n",
                effective.get("mode"),effective.get("policy"),snapshot.overridden(),values.size());
    }
}
