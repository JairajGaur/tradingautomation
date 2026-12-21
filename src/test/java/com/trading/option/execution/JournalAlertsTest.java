package com.trading.option.execution;

import com.trading.alert.*;
import com.trading.config.AppProperties;
import com.trading.config.UniverseLoader;
import com.trading.indicator.SwiftTrendDetector;
import com.trading.indicator.SwiftTrendScanner;
import com.trading.service.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JournalAlertsTest {
    @TempDir Path dir;
    private final MockEnvironment env=new MockEnvironment();
    private final AppProperties props=mock(AppProperties.class,RETURNS_DEEP_STUBS);
    private final UniverseLoader universe=mock(UniverseLoader.class);
    private final TelegramChannelSender telegram=mock(TelegramChannelSender.class);
    private final DesktopNotifier desktop=mock(DesktopNotifier.class);
    private final MarketHoursGuard hours=mock(MarketHoursGuard.class);
    private final BarDataManager bars=mock(BarDataManager.class);
    private final ApplicationEventPublisher events=mock(ApplicationEventPublisher.class);
    private final List<String> symbols=List.of("SPY");
    private NotificationControl controls;

    @BeforeEach void prepare() throws Exception {
        controls=new NotificationControl(dir,env);
        when(hours.isTradingAllowed()).thenReturn(true);
        when(universe.getUniverse()).thenReturn(symbols);
        when(telegram.isConfigured()).thenReturn(true);
        when(telegram.send(anyString(),anyString())).thenReturn(true);
        when(desktop.available()).thenReturn(true);
    }

    private AlertEngine engine(Alert... rules) {
        return new AlertEngine(props,universe,bars,telegram,desktop,hours,events,List.of(rules),Optional.of(controls));
    }
    private void save(Map<String,Boolean> changes) throws Exception {
        controls.save(new NotificationControl.Update(controls.view().revision(),changes));
    }
    private Alert alert(String id) {
        var rule=mock(Alert.class);
        when(rule.id()).thenReturn(id);
        when(rule.channelId()).thenReturn("room");
        when(rule.evaluate(symbols)).thenReturn(List.of(new AlertHit(id,"SPY","test",id)));
        return rule;
    }

    @Test void springJournalSaveChangesTheAlreadyRunningScheduler() throws Exception {
        env.getPropertySources().addLast(new YamlPropertySourceLoader()
                .load("app",new ClassPathResource("application.yml")).get(0));
        env.setProperty("app.option-execution.paper-journal",dir.toString());
        env.setProperty("app.option-execution.enabled","false");
        var paper=mock(PaperMonitor.class);
        when(paper.engine()).thenReturn(mock(PaperMain.class));
        var rule=alert("orb-up");
        try(var context=new AnnotationConfigApplicationContext()) {
            context.setEnvironment(env);
            context.registerBean(PaperMonitor.class,()->paper);
            context.registerBean(OptionSessionPolicy.class,()->new OptionSessionPolicy(env,null));
            context.registerBean(AppProperties.class,()->props);
            context.registerBean(UniverseLoader.class,()->universe);
            context.registerBean(BarDataManager.class,()->bars);
            context.registerBean(TelegramChannelSender.class,()->telegram);
            context.registerBean(DesktopNotifier.class,()->desktop);
            context.registerBean(MarketHoursGuard.class,()->hours);
            context.registerBean(Alert.class,()->rule);
            context.register(OptionJournalController.class,AlertEngine.class);
            context.refresh();
            var scheduler=context.getBean(AlertEngine.class);
            var journal=context.getBean(OptionJournalController.class);
            assertSame(journal.notificationControl(),context.getBean(NotificationControl.class));
            scheduler.tick();
            verifyNoInteractions(universe);
            journal.saveNotifications(new NotificationControl.Update(journal.notificationControl().view().revision(),
                    Map.of("alerts-enabled",true,"orb-up-enabled",true,"telegram-enabled",true)));
            scheduler.tick();
            verify(telegram).send("room","orb-up");
        }
    }

    @Test void allFiveOverrideDisabledStartupWithoutRecreatingScheduler() throws Exception {
        var rules=List.of("orb-up","orb-down","st-adx","swift-trend","option-vol-st")
                .stream().map(this::alert).toList();
        var worker=engine(rules.toArray(Alert[]::new));
        worker.tick();
        verifyNoInteractions(universe);
        save(Map.of("alerts-enabled",true,"telegram-enabled",true,"orb-up-enabled",true,
                "orb-down-enabled",true,"st-adx-enabled",true,"swift-scan-enabled",true,
                "option-vol-st-enabled",true));
        worker.tick();
        worker.tick();
        for(var a:rules) {
            verify(a).evaluate(symbols);
            verify(telegram).send("room",a.id());
        }
        verify(desktop,never()).notifyAlerts(any());
        var restored=new NotificationControl(dir,env);
        assertEquals(controls.view().values(),restored.view().values());
    }

    @Test void oldSavedAllOnAndSparseOffValuesSurviveMigration() throws Exception {
        var file=dir.resolve("notification-overrides.json");
        Files.writeString(file,"{}");
        assertTrue(new NotificationControl(dir,env).allows("orb-up",false));
        Files.writeString(file,"{\"orb-up-enabled\":false}");
        controls=new NotificationControl(dir,env);
        assertFalse(controls.allows("orb-up",true));
        assertTrue(controls.allows("orb-down",false));
        save(Map.of("alerts-enabled",false));
        assertFalse(controls.allows("orb-down",true));
        save(Map.of("alerts-enabled",true));
        assertTrue(controls.allows("orb-down",false));
        assertFalse(controls.allows("orb-up",true));
        Files.writeString(file,"invalid");
        assertFalse(new NotificationControl(dir,env).isAlertsEnabled());
    }

    @Test void disableBeforePrefetchAndDuringEvaluation() throws Exception {
        env.setProperty("app.alerts.enabled","true");
        env.setProperty("app.alerts.orb.up.enabled","true");
        controls=new NotificationControl(dir,env);
        var a=alert("orb-up");
        when(a.isEnabled()).thenReturn(true);
        var worker=engine(a);
        save(Map.of("orb-up-enabled",false));
        worker.tick();
        verifyNoInteractions(universe);
        save(Map.of("orb-up-enabled",true,"telegram-enabled",true,"desktop-enabled",true));
        when(a.evaluate(symbols)).thenAnswer(call->{
            save(Map.of("alerts-enabled",false));
            return List.of(new AlertHit("orb-up","SPY","up","test"));
        });
        worker.tick();
        verify(a).evaluate(symbols);
        verify(telegram,never()).send(any(),any());
        verify(desktop,never()).notifyAlerts(any());
        verifyNoInteractions(events);
    }

    @Test void desktopWorksAloneAndHonorsMarketHours() throws Exception {
        when(telegram.isConfigured()).thenReturn(false);
        var a=alert("option-vol-st");
        when(a.channelId()).thenReturn("");
        save(Map.of("alerts-enabled",true,"option-vol-st-enabled",true,"desktop-enabled",true));
        var worker=engine(a);
        when(hours.isTradingAllowed()).thenReturn(false,true);
        worker.tick();
        verifyNoInteractions(universe);
        worker.tick();
        verify(desktop).notifyAlerts(List.of(new DesktopNotifier.Fired("option-vol-st","SPY",null,null)));
        verify(telegram,never()).send(any(),any());
        verify(a).onDeliveryAttempted(any());
    }

    @Test void scheduledScansLeaveTheSharedSchedulerFreeAndDoNotOverlap() throws Exception {
        var started=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var rule=alert("orb-up");
        when(rule.evaluate(symbols)).thenAnswer(call->{
            started.countDown();
            release.await(5,java.util.concurrent.TimeUnit.SECONDS);
            return List.of();
        });
        save(Map.of("alerts-enabled",true,"orb-up-enabled",true));
        var worker=engine(rule);
        try {
            worker.scheduleTick();
            assertTrue(started.await(3,java.util.concurrent.TimeUnit.SECONDS));
            worker.scheduleTick();
            verify(rule).evaluate(symbols);
        } finally {
            release.countDown();
            worker.stop();
        }
    }

    @Test void swiftUsesJournalAndDedicatedChannel() throws Exception {
        var scanner=mock(SwiftTrendScanner.class);
        var config=mock(AppProperties.Alerts.SwiftScanCfg.class);
        when(scanner.config()).thenReturn(config);
        when(config.timeframe()).thenReturn("M1");
        when(config.telegramChatId()).thenReturn("swift-room");
        var result=mock(SwiftTrendDetector.Result.class);
        when(scanner.evaluate(eq("SPY"),anyList(),anyLong()))
                .thenReturn(new SwiftTrendScanner.Decision(true,result,"flip"));
        when(scanner.formatMessage(config,"SPY",result)).thenReturn("fired");
        var worker=engine(new SwiftTrendAlert(props,bars,scanner));
        save(Map.of("alerts-enabled",true,"swift-scan-enabled",true,"telegram-enabled",true));
        worker.tick();
        verify(telegram).send("swift-room","fired");
        verify(desktop,never()).notifyAlerts(any());
    }
}
