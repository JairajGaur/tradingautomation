package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OptionJournalTest {
    @TempDir Path dir;
    final ObjectMapper json=new ObjectMapper();
    final MockEnvironment env=new MockEnvironment();
    final String token="a".repeat(40);
    final String auth="Basic "+Base64.getEncoder().encodeToString(("journal:"+token).getBytes());
    final String url="/options/journal";
    final OptionExecution engine=mock(OptionExecution.class);
    OptionSessionPolicy policy;
    Path folder;
    MockMvc mvc;

    @BeforeEach void init() throws Exception {
        env.getPropertySources().addLast(new YamlPropertySourceLoader().load("app",new ClassPathResource("application.yml")).get(0));
        env.setProperty("app.option-execution.paper-journal",dir.resolve("paper").toString());
        env.setProperty("app.option-execution.enabled","true");
        env.setProperty("app.option-execution.routing","LIVE");
        env.setProperty("app.option-execution.token",token);
        env.setProperty("app.option-execution.journal",dir.toString());
        env.setProperty("broker.webull.api.account-id","test");
        var controller=mock(OptionExecutionController.class);
        when(controller.execution()).thenReturn(engine);
        folder=OptionExecution.journalDirectory(dir,OptionExecution.Routing.LIVE,"test");
        policy=new OptionSessionPolicy(env,null);
        mvc=MockMvcBuilders.standaloneSetup(new OptionJournalController(env,Optional.of(controller),Optional.empty(),policy)).build();
    }

    private NotificationControl.View notifications() throws Exception {
        String html=read(), marker="const notifState=";
        int at=html.indexOf(marker)+marker.length();
        return json.readValue(html.substring(at,html.indexOf(';',at)),NotificationControl.View.class);
    }

    @Test void notificationEditsAreImmediateRevisionCheckedAndSeparateFromTrading() throws Exception {
        Files.createDirectories(folder);
        var pause=Files.createFile(folder.resolve("LIVE_ENTRIES_PAUSED"));
        var before=notifications();
        assertFalse(before.values().get("alerts-enabled"));
        var request=new NotificationControl.Update(before.revision(),Map.of(
                "alerts-enabled",true,"orb-down-enabled",true,"option-vol-st-enabled",true));
        for(int expected:List.of(204,409))
            mvc.perform(put(url+"/notifications").contentType("application/json")
                    .content(json.writeValueAsBytes(request)).header("Host","localhost")
                    .header("Authorization",auth).header("Origin","http://localhost").header("X-Journal-Edit","1"))
                    .andExpect(status().is(expected));
        var after=notifications();
        assertNotEquals(before.revision(),after.revision());
        request.changes().forEach((key,value)->assertEquals(value,after.values().get(key)));
        assertFalse(after.values().get("orb-up-enabled"));
        assertTrue(Files.exists(pause));
        assertFalse(Files.exists(folder.resolve("strategy-overrides.json")));
        assertFalse(Files.exists(folder.resolve("session.json")));
        verifyNoInteractions(engine);
    }

    @Test void switchPersistsAndRequiresExplicitResume() throws Exception {
        var html=read();
        assertTrue(html.contains("live-switch"));
        int start=html.indexOf("const state=")+"const state=".length();
        var rev=json.readTree(html.substring(start,html.indexOf(";",start))).path("revision").asText();
        for(int expected:List.of(204,409))
            mvc.perform(put(url+"/live-entries").contentType("application/json")
                .content(json.writeValueAsString(new JournalSettings.Switch(rev,false,null)))
                .header("Host","localhost").header("Authorization",auth).header("Origin","http://localhost")
                .header("X-Journal-Edit","1")).andExpect(status().is(expected));
        var store=new JournalSettings(env,folder,engine,policy);
        store.save(new JournalSettings.Update(store.view().revision(),Map.of(),true));
        assertFalse(store.view().liveEntries());
        var key=store.view().revision();
        assertThrows(ResponseStatusException.class,()->store.switchEntries(new JournalSettings.Switch(key,true,null)));
        assertFalse(store.view().liveEntries());
        store.switchEntries(new JournalSettings.Switch(key,true,"ENABLE LIVE"));
        assertTrue(store.view().liveEntries());
        env.setProperty("app.option-execution.routing","SANDBOX");
        var sandbox=new JournalSettings(env,folder,engine,policy);
        assertNull(sandbox.view().liveEntries());
        assertThrows(ResponseStatusException.class,()->sandbox.switchEntries(
                new JournalSettings.Switch(sandbox.view().revision(),true,"ENABLE LIVE")));
        verifyNoInteractions(engine);
    }

    @Test void independentPaperSwitch() throws Exception {
        var store=new JournalSettings(env,folder,engine,policy);
        store.switchPaper(new JournalSettings.Switch(store.view().revision(),false,null));
        assertFalse(store.view().paperEntries());
        assertTrue(store.view().liveEntries());
        store.switchEntries(new JournalSettings.Switch(store.view().revision(),false,null));
        var again=new JournalSettings(env,folder,engine,policy);
        assertFalse(again.view().paperEntries());
        again.switchPaper(new JournalSettings.Switch(again.view().revision(),true,null));
        assertTrue(again.view().paperEntries());
        assertFalse(again.view().liveEntries());
    }

    @Test void localAuthenticationAndOrigin() throws Exception {
        mvc.perform(get(url).header("Host","localhost")).andExpect(status().isUnauthorized())
                .andExpect(header().exists("WWW-Authenticate"));
        mvc.perform(get(url).header("Host","external.example").header("Authorization",auth)).andExpect(status().isForbidden());
        mvc.perform(put(url+"/settings").contentType("application/json").content("{}")
                .header("Host","localhost").header("Authorization",auth)
                .header("X-Journal-Edit","1").header("Origin","https://external.example")).andExpect(status().isForbidden());
    }

    private String read() throws Exception {
        return mvc.perform(get(url).header("Host","localhost").header("Authorization",auth))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","private, no-store"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }
    @Test void refreshLoadsClosedTradesAndOpenPositionsWithoutBrokerCalls() throws Exception {
        assertTrue(read().contains("No saved session"));
        Files.createDirectories(folder);
        var state=new OptionLedger.State();
        state.mode="LIVE";
        state.date="2026-12-18";
        var ticket=OptionBroker.Ticket.newTicket(new OptionPlan("SPY261218C00727000",new BigDecimal("0.69"),
                new BigDecimal("1.04"),new BigDecimal("0.51")));
        state.reserve(ticket,"manual",1);
        var position=state.positions.get("SPY");
        position.fill=ticket.plan().limit();
        var path=folder.resolve("session.json");
        json.writeValue(path.toFile(),state);
        assertTrue(read().contains("$1.04"));
        state.finish(position,new BigDecimal("0.51"),2,"stop");
        json.writeValue(path.toFile(),state);
        byte[] before=Files.readAllBytes(path);
        var body=read();
        assertTrue(body.contains("SPY $727 CALL") && body.contains("$18.00") && body.contains("$982.00"));
        assertTrue(body.contains("<section class='report-metrics'>"));
        assertEquals(2,body.split("<div class='report-table'>",-1).length-1);
        assertTrue(body.contains(".report-metrics{display:grid"));
        assertTrue(body.contains("#settings .settings-sheet {"));
        assertFalse(body.contains("section{display:grid"));
        assertFalse(body.contains("article,div{"));
        assertFalse(body.contains(ticket.entry()) || body.contains(token));
        assertArrayEquals(before,Files.readAllBytes(path));
        verifyNoInteractions(engine);
    }
    @Test void newStrategyFieldsHaveJournalControlsAndBothDirections() throws Exception {
        String editor=read().split("const groups=")[1].split("const sides=")[0];
        for(String key:DirectionRules.fields(JournalSettings.BASE)) {
            if(!key.equals("range-gate")) assertTrue(editor.contains("['"+key+"'"),key);
            for(String side:List.of("call-","put-")) assertTrue(JournalSettings.KEYS.contains(side+key));
        }
        assertTrue(editor.contains("['protection-steps']"));
        assertTrue(JournalSettings.KEYS.contains("protection-steps"));
        assertFalse(JournalSettings.KEYS.contains("call-protection-steps"));
        assertFalse(JournalSettings.KEYS.contains("put-protection-steps"));
        assertTrue(DirectionRules.GLOBAL.contains("protection-steps"));
        assertTrue(editor.contains("['contracts'"));
        assertTrue(JournalSettings.KEYS.contains("contracts"));
        assertFalse(JournalSettings.KEYS.contains("call-contracts"));
        assertFalse(JournalSettings.KEYS.contains("put-contracts"));
        assertTrue(DirectionRules.GLOBAL.contains("contracts"));
        assertTrue(editor.contains("['stop-after-target'"));
        assertTrue(JournalSettings.KEYS.contains("stop-after-target"));
        assertFalse(JournalSettings.KEYS.contains("call-stop-after-target"));
        assertFalse(JournalSettings.KEYS.contains("put-stop-after-target"));
        assertTrue(DirectionRules.GLOBAL.contains("stop-after-target"));
        assertTrue(editor.contains("['size-by-risk'"));
        assertTrue(JournalSettings.KEYS.contains("size-by-risk"));
        assertFalse(JournalSettings.KEYS.contains("call-size-by-risk"));
        assertFalse(JournalSettings.KEYS.contains("put-size-by-risk"));
        assertTrue(DirectionRules.GLOBAL.contains("size-by-risk"));
    }

    @Test void sizeByRiskIsAccountWideAndDefaultsOff() throws Exception {
        var store=new JournalSettings(env,folder,engine,policy);
        assertFalse(engine.rules.limits().sizeByRisk);
        store.save(new JournalSettings.Update(store.view().revision(),Map.of("size-by-risk","true"),false));
        var loaded=new JournalSettings(env,folder,engine,policy);
        assertTrue(engine.rules.limits().sizeByRisk);
        assertEquals("true",loaded.view().values().get("size-by-risk"));
        assertThrows(ResponseStatusException.class,()->loaded.save(new JournalSettings.Update(
                loaded.view().revision(),Map.of("call-size-by-risk","true"),false)));
        assertThrows(ResponseStatusException.class,()->loaded.save(new JournalSettings.Update(
                loaded.view().revision(),Map.of("size-by-risk","yes"),false)));
    }

    @Test void stopAfterTargetIsAccountWideAndDefaultsOff() throws Exception {
        var store=new JournalSettings(env,folder,engine,policy);
        assertFalse(engine.rules.limits().stopAfterTarget);
        store.save(new JournalSettings.Update(store.view().revision(),Map.of("stop-after-target","true"),false));
        var loaded=new JournalSettings(env,folder,engine,policy);
        assertTrue(engine.rules.limits().stopAfterTarget);
        assertEquals("true",loaded.view().values().get("stop-after-target"));
        assertThrows(ResponseStatusException.class,()->loaded.save(new JournalSettings.Update(
                loaded.view().revision(),Map.of("call-stop-after-target","true"),false)));
        assertThrows(ResponseStatusException.class,()->loaded.save(new JournalSettings.Update(
                loaded.view().revision(),Map.of("stop-after-target","yes"),false)));
    }

    @Test void contractsAreAccountWideForNewTickets() throws Exception {
        var store=new JournalSettings(env,folder,engine,policy);
        assertEquals(1,engine.rules.limits().contracts);
        store.save(new JournalSettings.Update(store.view().revision(),Map.of("contracts","3"),false));
        var loaded=new JournalSettings(env,folder,engine,policy);
        assertEquals(3,engine.rules.limits().contracts);
        assertEquals(3,engine.rules.limits().call.contracts);
        assertEquals(3,engine.rules.limits().put.contracts);
        assertThrows(ResponseStatusException.class,()->loaded.save(new JournalSettings.Update(
                loaded.view().revision(),Map.of("call-contracts","2"),false)));
        assertThrows(ResponseStatusException.class,()->loaded.save(new JournalSettings.Update(
                loaded.view().revision(),Map.of("contracts","0"),false)));
    }

    @Test void protectionStepsAreAccountWideAndInheritLegacySides() throws Exception {
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("strategy-overrides.json"),
                json.writeValueAsString(Map.of("call-protection-steps","20/0,30/10,40/20,60/40")));
        var store=new JournalSettings(env,folder,engine,policy);
        var limits=engine.rules.limits();
        assertEquals(limits.call.steps,limits.put.steps);
        assertEquals(4,limits.call.steps.size());
        assertEquals(60,limits.put.steps.get(0).gain());
        assertEquals("20/0,30/10,40/20,60/40",store.view().values().get("protection-steps"));
        store.save(new JournalSettings.Update(store.view().revision(),Map.of("protection-steps","OFF"),false));
        assertTrue(engine.rules.limits().call.steps.isEmpty());
        assertTrue(engine.rules.limits().put.steps.isEmpty());
        store.save(new JournalSettings.Update(store.view().revision(),Map.of("protection-steps","20/0,30/10"),false));
        assertEquals(2,engine.rules.limits().call.steps.size());
        assertEquals(engine.rules.limits().call.steps,engine.rules.limits().put.steps);
        assertThrows(ResponseStatusException.class,()->store.save(new JournalSettings.Update(
                store.view().revision(),Map.of("call-protection-steps","10/1"),false)));
        Files.writeString(folder.resolve("strategy-overrides.json"),
                json.writeValueAsString(Map.of("call-protection-steps","20/0","put-protection-steps","30/10")));
        assertThrows(IllegalArgumentException.class,()->new JournalSettings(env,folder,engine,policy));
    }

    @Test void independentOverridesSurviveReloadAndCannotOverrideAccountRisk() throws Exception {
        var store=new JournalSettings(env,folder,engine,policy);
        store.save(new JournalSettings.Update(store.view().revision(),Map.of(
                "call-setups","fresh,orb","put-mode","plain","put-min-premium","0.05",
                "protection-steps","10/1","put-max-hold-minutes","8",
                "call-target-pct","70","put-stop-buffer-pct","10"),false));
        var loaded=new JournalSettings(env,folder,engine,policy);
        var l=engine.rules.limits();
        assertEquals(List.of("fresh"),l.call.setups);
        assertTrue(l.call.rangeGate);
        assertTrue(l.put.plain && l.put.enabled());
        assertFalse(l.put.stockEma || l.put.stockTrend || l.put.rangeGate || l.put.freshStockStop);
        assertEquals(0,l.put.minStockAdx);
        assertEquals(8,l.put.holdMinutes);
        assertEquals(new BigDecimal("0.70"),l.call.target);
        assertEquals(new BigDecimal("0.90"),OptionPlan.protectiveStop(BigDecimal.ONE,l.put));
        assertEquals(new BigDecimal("1.01"),OptionEngine.protectedPrice(BigDecimal.ONE,new BigDecimal("1.11"),BigDecimal.ZERO,l.put));
        assertEquals(l.call.steps,l.put.steps);
        assertEquals(l.steps,l.call.steps);
        for(String key:List.of("put-daily-max-drawdown","call-routing","put-mode","call-ema-fast"))
            assertThrows(ResponseStatusException.class,()->loaded.save(new JournalSettings.Update(
                    loaded.view().revision(),Map.of(key,"100"),false)));
        loaded.save(new JournalSettings.Update(loaded.view().revision(),Map.of("call-mode","off","put-mode","off"),false));
        assertTrue(engine.rules.limits().paused());
        loaded.save(new JournalSettings.Update(loaded.view().revision(),Map.of(),true));
        assertFalse(engine.rules.limits().paused());
        assertFalse(engine.rules.limits().put.plain);
    }

    @Test void directionalOrbOffSurvivesReloadOfLegacySettings() throws Exception {
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("strategy-overrides.json"),
                json.writeValueAsString(Map.of("setups","orb,fresh,reversal","range-gate","true")));
        var store=new JournalSettings(env,folder,engine,policy);
        assertTrue(engine.rules.limits().call.rangeGate && engine.rules.limits().put.rangeGate);
        store.save(new JournalSettings.Update(store.view().revision(),
                Map.of("call-orb-gate","false"),false));
        var loaded=new JournalSettings(env,folder,engine,policy);
        assertEquals("false",loaded.view().values().get("call-orb-gate"));
        assertFalse(engine.rules.limits().call.rangeGate);
        assertTrue(engine.rules.limits().put.rangeGate);
        assertEquals(List.of("fresh","reversal"),engine.rules.limits().call.setups);
        assertEquals(List.of("fresh","reversal"),engine.rules.limits().put.setups);
    }

    @Test void continuationStockSettingsAreIndependentAndPersist() throws Exception {
        var store=new JournalSettings(env,folder,engine,policy);
        store.save(new JournalSettings.Update(store.view().revision(),Map.of(
                "put-continuation-stock-gate","true","put-continuation-min-stock-adx","0",
                "put-continuation-frames","3,5,15,30,60","put-continuation-min-agree","3",
                "put-continuation-st-factor","2","put-continuation-max-pullback-pct","30"),false));
        var loaded=new JournalSettings(env,folder,engine,policy);
        var l=engine.rules.limits();
        assertTrue(l.put.continuationStockGate);
        assertFalse(l.call.continuationStockGate);
        assertEquals(3,l.put.continuationAgreement);
        assertEquals(0,l.put.continuationAdx);
        assertEquals(20,l.put.minStockAdx);
        assertEquals("true",policy.policy().get("putContinuationStockGate"));
        assertEquals("false",policy.policy().get("callContinuationStockGate"));
        loaded.save(new JournalSettings.Update(loaded.view().revision(),Map.of(
                "put-continuation-method","sustained-st","put-continuation-st-anchor","either",
                "put-continuation-establish-minutes","15","put-continuation-st-slope","false"),false));
        assertEquals("sustained-st",engine.rules.limits().put.continuationMethod);
        assertEquals("opening",engine.rules.limits().call.continuationMethod);
        assertEquals("either",policy.policy().get("putContinuationStAnchor"));
        assertEquals("15",policy.policy().get("putContinuationEstablishMinutes"));
        assertThrows(ResponseStatusException.class,()->loaded.save(new JournalSettings.Update(
                loaded.view().revision(),Map.of("put-continuation-min-agree","2"),false)));
    }

    @Test void volumeFilterAndStockStDirectionPersistIndependently() throws Exception {
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("strategy-overrides.json"),
                json.writeValueAsString(Map.of("call-mode","custom","put-mode","custom")));
        var inherited=new JournalSettings(env,folder,engine,policy);
        assertTrue(engine.rules.limits().call.volumeFilter && engine.rules.limits().put.volumeFilter);
        assertFalse(engine.rules.limits().call.stockStDirection || engine.rules.limits().put.stockStDirection);
        assertEquals(5,engine.rules.limits().call.stockStMinutes);
        inherited.save(new JournalSettings.Update(inherited.view().revision(),Map.of(
                "call-volume-filter","false","put-volume-filter","false",
                "call-stock-st-direction","true","put-stock-st-direction","true",
                "call-stock-st-minutes","5","put-stock-st-minutes","15"),false));
        var loaded=new JournalSettings(env,folder,engine,policy);
        assertFalse(engine.rules.limits().call.volumeFilter || engine.rules.limits().put.volumeFilter);
        assertTrue(engine.rules.limits().call.stockStDirection && engine.rules.limits().put.stockStDirection);
        assertEquals(5,engine.rules.limits().call.stockStMinutes);
        assertEquals(15,engine.rules.limits().put.stockStMinutes);
        assertEquals("false",policy.policy().get("callVolumeFilter"));
        assertEquals("true",policy.policy().get("putStockStDirection"));
        assertEquals("15",policy.policy().get("putStockStMinutes"));
        loaded.save(new JournalSettings.Update(loaded.view().revision(),Map.of(
                "call-volume-filter","true","put-stock-st-direction","false"),false));
        assertTrue(engine.rules.limits().call.volumeFilter);
        assertFalse(engine.rules.limits().put.volumeFilter);
        assertTrue(engine.rules.limits().call.stockStDirection);
        assertFalse(engine.rules.limits().put.stockStDirection);
        assertThrows(ResponseStatusException.class,()->loaded.save(new JournalSettings.Update(
                loaded.view().revision(),Map.of("call-stock-st-minutes","7"),false)));
    }

    @Test void openingRangeFadePersistsIndependently() throws Exception {
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("strategy-overrides.json"),
                json.writeValueAsString(Map.of("call-mode","custom","put-mode","custom")));
        var inherited=new JournalSettings(env,folder,engine,policy);
        assertFalse(engine.rules.limits().call.orbFade || engine.rules.limits().put.orbFade);
        inherited.save(new JournalSettings.Update(inherited.view().revision(),Map.of(
                "call-orb-fade","true","put-orb-fade","false","call-range-minutes","15","put-range-minutes","15"),false));
        var loaded=new JournalSettings(env,folder,engine,policy);
        assertTrue(engine.rules.limits().call.orbFade);
        assertFalse(engine.rules.limits().put.orbFade);
        assertEquals(15,engine.rules.limits().call.rangeMinutes);
        assertEquals("true",policy.policy().get("callOrbFade"));
        assertEquals("false",policy.policy().get("putOrbFade"));
        loaded.save(new JournalSettings.Update(loaded.view().revision(),Map.of(
                "put-orb-fade","true","call-orb-fade","false"),false));
        assertFalse(engine.rules.limits().call.orbFade);
        assertTrue(engine.rules.limits().put.orbFade);
        loaded.save(new JournalSettings.Update(loaded.view().revision(),Map.of(
                "call-stock-st-minutes","1","put-stock-st-minutes","3",
                "call-orb-st-minutes","15","put-orb-st-minutes","30",
                "call-orb-fade-st-minutes","5","put-orb-fade-st-minutes","15"),false));
        var faded=new JournalSettings(env,folder,engine,policy);
        assertEquals(1,engine.rules.limits().call.stockStMinutes);
        assertEquals(3,engine.rules.limits().put.stockStMinutes);
        assertEquals(15,engine.rules.limits().call.orbStMinutes);
        assertEquals(30,engine.rules.limits().put.orbStMinutes);
        assertEquals(5,engine.rules.limits().call.orbFadeStMinutes);
        assertEquals(15,engine.rules.limits().put.orbFadeStMinutes);
        assertEquals("15",policy.policy().get("callOrbStMinutes"));
        assertEquals("5",policy.policy().get("callOrbFadeStMinutes"));
        assertEquals("15",policy.policy().get("putOrbFadeStMinutes"));
        assertThrows(ResponseStatusException.class,()->faded.save(new JournalSettings.Update(
                faded.view().revision(),Map.of("call-orb-st-minutes","7"),false)));
        assertThrows(ResponseStatusException.class,()->faded.save(new JournalSettings.Update(
                faded.view().revision(),Map.of("call-orb-fade-st-minutes","7"),false)));
        faded.save(new JournalSettings.Update(faded.view().revision(),Map.of(
                "call-range-minutes","15","put-range-minutes","15",
                "call-orb-fade-range-minutes","5","put-orb-fade-range-minutes","15"),false));
        var ranged=new JournalSettings(env,folder,engine,policy);
        assertEquals(15,engine.rules.limits().call.rangeMinutes);
        assertEquals(5,engine.rules.limits().call.orbFadeRangeMinutes);
        assertEquals(15,engine.rules.limits().put.orbFadeRangeMinutes);
        assertEquals("5",policy.policy().get("callOrbFadeRangeMinutes"));
        assertEquals("15",policy.policy().get("putRangeMinutes"));
        assertThrows(ResponseStatusException.class,()->ranged.save(new JournalSettings.Update(
                ranged.view().revision(),Map.of("call-confirmation-minutes","5","call-orb-fade-range-minutes","7"),false)));
    }

    @Test void liveSaveReloadAndRestore() throws Exception {
        var html=read();
        int start=html.indexOf("const state=")+"const state=".length();
        var data=json.readTree(html.substring(start,html.indexOf(";",start)));
        assertEquals(JournalSettings.KEYS.size(),data.path("values").size());
        var body=json.writeValueAsString(new JournalSettings.Update(data.path("revision").asText(),
                Map.of("symbols","AMD,SPY","max-positions","2","min-stock-adx","25","require-new-flip-after-loss","false"),false));
        for(int expected:List.of(204,409))
            mvc.perform(put(url+"/settings").contentType("application/json").content(body).header("Host","localhost")
                .header("Authorization",auth).header("Origin","http://localhost").header("X-Journal-Edit","1"))
                .andExpect(status().is(expected));
        assertEquals(2,engine.rules.limits().positions);
        assertEquals("AMD,SPY",policy.policy().get("symbols"));
        var store=new JournalSettings(env,folder,engine,policy);
        assertEquals("AMD,SPY",store.view().values().get("symbols"));
        assertEquals(25,engine.rules.limits().minStockAdx);
        assertFalse(engine.rules.limits().requireNewFlipAfterLoss);
        assertEquals("25",policy.policy().get("minStockAdx"));
        store.save(new JournalSettings.Update(store.view().revision(),Map.of("setups","orb",
                "st-frames","1,5,15","min-reward-risk","1.75","external-closures","true",
                "initial-balance","500","daily-max-drawdown","30"),false));
        assertTrue(engine.rules.limits().rangeGate);
        assertEquals("true",policy.policy().get("callOrbGate"));
        assertTrue(engine.rules.limits().paused()); // ORB alone is not an option entry setup.
        store.save(new JournalSettings.Update(store.view().revision(),
                Map.of("call-setups","fresh,orb","call-orb-gate","false","put-setups","reversal","put-orb-gate","true"),false));
        assertFalse(engine.rules.limits().call.rangeGate);
        assertTrue(engine.rules.limits().put.rangeGate);
        assertEquals(List.of("fresh"),engine.rules.limits().call.setups);
        assertEquals("false",policy.policy().get("callOrbGate"));
        assertEquals("true",policy.policy().get("putOrbGate"));
        assertEquals("1.75",policy.policy().get("minRewardRisk"));
        assertEquals("true",policy.policy().get("externalClosures"));
        assertEquals("30",engine.rules.maxDrawdown().toString());
        assertThrows(ResponseStatusException.class,()->store.save(new JournalSettings.Update(
                store.view().revision(),Map.of("st-frames","5,15"),false)));
        store.save(new JournalSettings.Update(store.view().revision(),Map.of(),true));
        assertEquals(3,engine.rules.limits().positions);
        assertEquals(20,engine.rules.limits().minStockAdx);
        assertTrue(engine.rules.limits().requireNewFlipAfterLoss);
        verifyNoInteractions(engine);
    }
    @Test void emptySelectionPersistsAndResumesOnlySelectedSetups() throws Exception {
        var store=new JournalSettings(env,folder,engine,policy);
        store.save(new JournalSettings.Update(store.view().revision(),Map.of("setups",""),false));
        var reloaded=new JournalSettings(env,folder,engine,policy);
        assertTrue(engine.rules.limits().setups.isEmpty());
        assertEquals("",policy.policy().get("setups"));
        for(String mode:List.of("PAPER","SANDBOX","LIVE")) {
            var state=new OptionLedger.State();
            state.mode=mode;
            if(mode.equals("PAPER")) new PaperOptionBroker(state,engine.rules);
            state.configure(engine.rules,java.time.LocalTime.of(16,0));
            assertTrue(state.entriesHalted());
            assertTrue(state.full());
            assertTrue(state.cancelPending(java.time.LocalDate.MAX,java.time.Instant.EPOCH));
            assertFalse(state.drawdownHalt);
            assertFalse(state.entryLimitHalt);
        }
        reloaded.save(new JournalSettings.Update(reloaded.view().revision(),Map.of("setups","fresh,wick"),false));
        assertEquals(List.of("fresh","wick"),engine.rules.limits().setups);
        var state=new OptionLedger.State();
        state.configure(engine.rules,java.time.LocalTime.of(16,0));
        assertFalse(state.entriesHalted());
    }

    @Test void invalidEditsAndRoutingNeverPersist() throws Exception {
        var store=new JournalSettings(env,folder,engine,policy);
        var before=store.view();
        for(var change:List.of(Map.of("enabled","true"),Map.of("routing","SANDBOX"),Map.of("max-positions","0"),
                Map.of("contracts","0"),Map.of("contracts","101"),Map.of("entry-end","16:00"),Map.of("setups","oops")))
            assertThrows(ResponseStatusException.class,()->store.save(new JournalSettings.Update(before.revision(),change,false)));
        assertEquals(before,store.view());
        assertFalse(Files.exists(folder.resolve("strategy-overrides.json")));
    }
}
