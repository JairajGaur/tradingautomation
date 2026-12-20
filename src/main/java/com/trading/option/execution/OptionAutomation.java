package com.trading.option.execution;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Every capability is opt-in. The sandbox sign-off is an operator attestation, not a test result. */
@ConfigurationProperties("app.option-execution.automation")
record OptionAutomation(boolean enabled, boolean entriesEnabled, boolean trailingEnabled,
                        boolean liquidationEnabled, boolean liveEnabled, boolean sandboxVerified) {
    static final OptionAutomation OFF=new OptionAutomation(false,false,false,false,false,false);
}
