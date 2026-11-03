package com.trading;

import com.trading.config.AppProperties;
import com.trading.service.ExpiryCloseScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.core.env.Environment;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@TestPropertySource(properties={"broker.webull.api.app-key=test", "broker.webull.api.app-secret=test", "app.expiry-close.enabled=false"})
class CloseOnlyConfigurationTest {
    @Autowired AppProperties props;
    @Autowired Environment env;
    @Autowired ExpiryCloseScheduler scheduler;
    @Test void sharedConfigurationDisablesAllAlertScansAndAutomaticStrategies() {
        assertFalse(props.alerts().enabled());
        assertFalse(props.engine().tradingEnabled());
        assertEquals("false",env.getProperty("app.notifications.desktop-enabled"));
        assertEquals("false",env.getProperty("app.llm.enabled"));
        assertNotNull(scheduler);
    }
}
