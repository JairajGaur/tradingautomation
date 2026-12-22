package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ReplaySettingsTest {
    @TempDir Path dir;
    private final ObjectMapper json=new ObjectMapper();

    private StandardEnvironment setup(String mode) throws Exception {
        var env=ReplaySettings.environment(dir.resolve(".env"));
        var map=new HashMap<String,Object>();
        map.put("app.option-execution.enabled",!mode.equals("PAPER"));
        map.put("app.option-execution.routing",mode);
        map.put("app.option-execution.paper-journal",dir.resolve("paper").toString());
        map.put("app.option-execution.journal",dir.resolve("broker").toString());
        map.put("broker.webull.api.account-id","fixture");
        env.getPropertySources().addFirst(new MapPropertySource("fixture",map));
        return env;
    }

    private PaperMain load(StandardEnvironment env) throws Exception {
        var engine=new PaperMain(Clock.systemUTC(),dir.resolve("sim"),null,json,m->true);
        ReplaySettings.apply(env,engine);
        return engine;
    }

    @Test void readsEverySavedFieldWithOnlyReplayExceptionsAndNoWrites() throws Exception {
        var env=setup("PAPER");
        var folder=Files.createDirectory(dir.resolve("paper"));
        var overrides=folder.resolve("strategy-overrides.json");
        var saved=new HashMap<String,String>();
        for(var key:JournalSettings.KEYS) saved.put(key,JournalSettings.BASE.contains(key)
                ?env.getRequiredProperty("app.option-execution."+key):"inherit");
        saved.putAll(Map.of("initial-balance","777","min-premium","1.00","max-premium","1.10","max-otm","1",
                "paper-guardrails","true","symbols","AMD","setups","reversal,orb","auto-distance","true",
                "st-frames","1,15","max-positions","2"));
        saved.putAll(Map.of("daily-max-drawdown","23","daily-profit-goal","71","entry-start","10:00",
                "roll-time","13:15","st-exits","true","st-levels","true","min-stock-adx","33","target-pct","40"));
        var original=json.writeValueAsBytes(saved);
        Files.write(overrides,original);
        Files.writeString(folder.resolve("session.json"),"must not be opened as a ledger");
        Files.createFile(folder.resolve("EMA20_ENTRY"));
        var engine=load(env);
        var limits=engine.rules.limits();
        assertEquals(500,limits.initial.intValueExact());
        assertEquals(10,limits.depth);
        assertTrue(OptionPlan.validPremium(new BigDecimal("0.01"),false,limits));
        assertTrue(OptionPlan.validPremium(new BigDecimal("5.00"),false,limits));
        assertFalse(OptionPlan.validPremium(BigDecimal.ZERO,false,limits));
        assertEquals(List.of("AMD"),limits.symbols);
        assertEquals(List.of("reversal"),limits.setups);
        assertEquals(List.of(1,15),limits.frames);
        assertTrue(limits.levels && limits.levelExits && limits.autoDistance && engine.ema20Entry);
        assertTrue(limits.rangeGate);
        assertEquals(33,limits.minStockAdx);
        assertEquals(2,limits.positions);
        assertEquals(23,engine.rules.maxDrawdown().intValueExact());
        assertEquals(71,engine.rules.goal().intValueExact());
        assertEquals(LocalTime.of(10,0),limits.start);
        assertEquals(LocalTime.of(13,15),engine.rules.roll());
        assertEquals(0,limits.target.compareTo(new BigDecimal(".40")));
        assertArrayEquals(original,Files.readAllBytes(overrides));
        assertEquals("must not be opened as a ledger",Files.readString(folder.resolve("session.json")));
        assertFalse(Files.exists(folder.resolve("session.lock")));
        saved.put("auto-distance","false");
        saved.put("setups","");
        saved.put("paper-guardrails","false");
        Files.write(overrides,json.writeValueAsBytes(saved));
        var fresh=load(env);
        assertTrue(fresh.unrestricted());
        assertTrue(fresh.rules.limits().setups.isEmpty());
        assertFalse(fresh.rules.limits().autoDistance);
        assertTrue(limits.autoDistance);
    }

    @Test void brokerPolicyUsesOnlyTheMatchingRouteAndAccount() throws Exception {
        for(String mode:List.of("SANDBOX","LIVE")) {
            var env=setup(mode);
            var expected=OptionExecution.journalDirectory(dir.resolve("broker"),OptionExecution.Routing.valueOf(mode),"fixture");
            assertEquals(expected,ReplaySettings.directory(env));
            var file=Files.createDirectories(expected).resolve("strategy-overrides.json");
            String setups=mode.equals("LIVE")?"wick":"continuation";
            Files.write(file,json.writeValueAsBytes(Map.of("setups",setups,"paper-guardrails","false")));
            var engine=load(env);
            assertFalse(engine.unrestricted());
            assertEquals(List.of(setups),engine.rules.limits().setups);
            assertFalse(Files.exists(expected.resolve("session.json")));
        }
        assertThrows(IllegalStateException.class,()->load(setup("PREVIEW")));
    }

    @Test void symbolOverrideIsExclusiveToTheTemporaryReplay() throws Exception {
        var env=setup("PAPER");
        var source=Files.createDirectory(dir.resolve("paper"));
        var file=source.resolve("strategy-overrides.json");
        var saved=json.writeValueAsBytes(Map.of("symbols","SPY,QQQ"));
        Files.write(file,saved);
        env.getPropertySources().addFirst(new MapPropertySource("replay",Map.of("ARCHIVE_PAPER_SYMBOLS","SPY")));
        assertEquals(List.of("SPY"),load(env).rules.limits().symbols);
        assertArrayEquals(saved,Files.readAllBytes(file));
        assertFalse(Files.exists(source.resolve("session.json")));
    }

    @Test void explicitExpiryIsExclusiveAndLeavesNormalRollAlone() {
        var session=LocalDate.of(2026,11,6);
        var next=session.plusDays(3);
        var clock=Clock.fixed(session.atTime(10,0).atZone(ZoneId.of("America/New_York")).toInstant(),ZoneOffset.UTC);
        class Fixture extends PaperMain {
            private final LocalDate pin;
            private final boolean simulated;
            Fixture(Clock time,LocalDate pin,boolean simulated) {
                super(time,dir,null,new ObjectMapper(),m->true);
                this.pin=pin;
                this.simulated=simulated;
                rules=Rules.from(Map.of("paper-guardrails","true","roll-time","13:15")::get);
            }
            @Override boolean paperUniverse(){return simulated;}
            @Override LocalDate replayExpiry(){return pin;}
            @Override boolean listed(String root,LocalDate date){return date.equals(session) || date.equals(next);}
            @Override LocalDate nextListed(String root,LocalDate from){return next;}
        }
        var pinned=new Fixture(clock,next,true);
        assertEquals(next,pinned.selectedExpiry("SPY",session));
        assertEquals(LocalTime.of(13,15),pinned.rules.roll());
        assertNull(new Fixture(clock,session.plusDays(1),true).selectedExpiry("SPY",session));
        assertEquals(session,new Fixture(clock,next,false).selectedExpiry("SPY",session));
        assertEquals(session,new Fixture(clock,null,true).selectedExpiry("SPY",session));
        assertEquals(next,new Fixture(Clock.offset(clock,Duration.ofHours(4)),null,true).selectedExpiry("SPY",session));
    }

    @Test void missingOverridesUseStartupAndInvalidOverridesFailClosed() throws Exception {
        Files.writeString(dir.resolve(".env"),"OPTIONS_MAX_HOLD_MINUTES='19'\n");
        var env=setup("PAPER");
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        assertEquals(19,load(env).rules.limits().holdMinutes);
        var folder=Files.createDirectory(dir.resolve("paper"));
        var file=folder.resolve("strategy-overrides.json");
        Files.writeString(file,"{\"routing\":\"LIVE\"}");
        assertThrows(IllegalArgumentException.class,()->load(env));
        Files.writeString(file,"{\"max-positions\":\"0\"}");
        assertThrows(IllegalArgumentException.class,()->load(env));
    }
}
