package com.trading.option.execution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Dedicated serial worker so broker latency never blocks the application's alert scheduler. */
@Component
@ConditionalOnExpression("'${broker.provider:webull}' == 'webull' && ${app.option-execution.enabled:false} && ${app.option-execution.automation.enabled:false}")
final class OptionMonitor {
    private static final Logger log=LoggerFactory.getLogger(OptionMonitor.class);
    private final OptionExecution execution;
    private final ScheduledThreadPoolExecutor worker=new ScheduledThreadPoolExecutor(1, r -> {
        Thread thread=new Thread(r,"options-reconciliation");
        thread.setDaemon(true);
        return thread;
    });

    OptionMonitor(OptionExecutionController controller, OptionExecution.Settings settings) {
        if (settings.token()==null || settings.token().isBlank() || settings.token().length()<32)
            throw new IllegalStateException("Options automation requires local control authentication");
        execution=controller.execution();
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    void start() {
        worker.scheduleWithFixedDelay(()-> {
            try {
                execution.poll();
            } catch (Exception problem) {
                var frame=java.util.Arrays.stream(problem.getStackTrace())
                        .filter(f->f.getClassName().startsWith("com.trading.option.execution."))
                        .filter(f->!f.getMethodName().equals("require") && !f.getMethodName().equals("check"))
                        .findFirst().map(StackTraceElement::toString).orElse("unknown");
                log.error("Options cycle blocked ({}) at {}. Reconcile the session and broker before resuming.",
                        problem.getClass().getSimpleName(),frame);
            }
        },0,10,TimeUnit.SECONDS);
    }

    @jakarta.annotation.PreDestroy void stop() { worker.shutdown(); }
}
