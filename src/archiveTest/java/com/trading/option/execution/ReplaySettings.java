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
            default -> throw new IllegalArgumentException("Unknown comparison profile");
        }
        // Broker journals enforce guardrails even when the paper-only checkbox is off.
        var effective=policy.policy();
        boolean guarded=profile.equals("standard")?"GUARDED".equals(effective.get("policy"))
                :!"false".equalsIgnoreCase(System.getenv("ARCHIVE_PAPER_GUARDRAILS"));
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
