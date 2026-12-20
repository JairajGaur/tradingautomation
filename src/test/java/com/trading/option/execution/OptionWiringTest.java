package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.config.AppProperties;
import com.trading.option.*;
import com.trading.service.*;
import com.trading.webull.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OptionWiringTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(OptionExecutionController.class, OptionMonitor.class)
            .withBean(WebullV3Client.class,()->mock(WebullV3Client.class))
            .withBean(WebullApiProperties.class,()->mock(WebullApiProperties.class))
            .withBean(AppProperties.class,()->mock(AppProperties.class))
            .withBean(OptionContractService.class,()->mock(OptionContractService.class))
            .withBean(OptionBarDataManager.class,()->mock(OptionBarDataManager.class))
            .withBean(MarketDataService.class,()->mock(MarketDataService.class))
            .withBean(MarketHoursGuard.class,()->mock(MarketHoursGuard.class))
            .withBean(RiskManager.class,()->mock(RiskManager.class))
            .withBean(ObjectMapper.class,()->new ObjectMapper());

    private ApplicationContextRunner trialConfig() {
        return context.withInitializer(new org.springframework.boot.test.context.ConfigDataApplicationContextInitializer())
            .withPropertyValues("OPTIONS_TRIAL_ROUTE=LIVE",
                "OPTIONS_TRIAL_CLOSE=16:00","OPTIONS_TRIAL_JOURNAL=/tmp/mock-options-journal",
                "APP_OPTIONEXECUTION_TOKEN="+"t".repeat(64),"OPTIONS_SANDBOX_VERIFIED=false");
    }

    @Test void actualYamlChoosesExactlyOneScheduler() {
        var both=trialConfig().withUserConfiguration(PaperMonitor.class)
            .withBean(TelegramChannelSender.class,()->mock(TelegramChannelSender.class));
        both.withPropertyValues("OPTIONS_LIVE_TRIAL=false").run(c->{
            assertThat(c).hasSingleBean(PaperMonitor.class).doesNotHaveBean(OptionMonitor.class)
                    .doesNotHaveBean(OptionExecutionController.class);
            verifyNoInteractions(c.getBean(WebullV3Client.class));
        });
        both.withPropertyValues("OPTIONS_LIVE_TRIAL=true").run(c->{
            assertThat(c).hasSingleBean(OptionMonitor.class).doesNotHaveBean(PaperMonitor.class);
            verifyNoInteractions(c.getBean(WebullV3Client.class));
        });
    }

    @Test void actualYamlOffHasNoOrderRoutesOrWorker() {
        trialConfig().withPropertyValues("OPTIONS_LIVE_TRIAL=false").run(c ->
            assertThat(c).doesNotHaveBean(OptionMonitor.class).doesNotHaveBean(OptionExecutionController.class));
    }

    @Test void trialDoesNotSelfCertifySandbox() {
        trialConfig().withPropertyValues("OPTIONS_LIVE_TRIAL=true").run(c -> {
            assertThat(c).hasSingleBean(OptionMonitor.class);
            var cfg=c.getBean(OptionExecution.Settings.class);
            var auto=c.getBean(OptionAutomation.class);
            assertThat(cfg.routing()).isEqualTo(OptionExecution.Routing.LIVE);
            assertThat(cfg.sessionClose()).isEqualTo(java.time.LocalTime.of(16,0));
            assertThat(cfg.journal().isAbsolute() && cfg.liveConfirmed() && cfg.stopReplaceEnabled()).isTrue();
            assertThat(auto.enabled() && auto.liveEnabled() && auto.entriesEnabled()
                    && auto.trailingEnabled() && auto.liquidationEnabled()).isTrue();
            assertThat(auto.sandboxVerified()).isFalse();
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> c.getBean(OptionExecutionController.class).execution().arm(true));
            verifyNoInteractions(c.getBean(WebullV3Client.class));
        });
    }

    @Test void disabledByDefault() {
        context.run(c -> assertThat(c).doesNotHaveBean(OptionExecutionController.class));
    }

    @Test void noCredentialsNoRoutesAndPreviewCannotSubmit() {
        String token="x".repeat(36);
        context.withPropertyValues("app.option-execution.enabled=true","app.option-execution.token="+token,
                "app.option-execution.routing=PREVIEW").run(c -> {
            assertThat(c).hasSingleBean(OptionExecutionController.class).doesNotHaveBean(OptionMonitor.class);
            var mvc=MockMvcBuilders.standaloneSetup(c.getBean(OptionExecutionController.class)).build();
            String route="/api/options/execution/brackets";
            mvc.perform(post(route)).andExpect(status().isForbidden());
            mvc.perform(post(route).header("Authorization","Bearer "+token)
                    .contentType("application/json").content("{\"symbol\":\"SPY261218C00719000\",\"limit\":1}"))
                    .andExpect(status().isConflict());
            verifyNoInteractions(c.getBean(WebullV3Client.class));
        });
    }

    @Test void automationNeedsBothOptIns() {
        context.withPropertyValues("app.option-execution.automation.enabled=true")
            .run(c->assertThat(c).doesNotHaveBean(OptionMonitor.class));
        context.withPropertyValues("app.option-execution.enabled=true","app.option-execution.automation.enabled=true",
            "app.option-execution.token="+"a".repeat(40),"app.option-execution.routing=SANDBOX")
            .run(c->assertThat(c).hasSingleBean(OptionMonitor.class));
    }
}
