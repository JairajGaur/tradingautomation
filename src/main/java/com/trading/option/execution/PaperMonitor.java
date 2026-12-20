package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.option.OptionBarDataManager;
import com.trading.option.OptionContractService;
import com.trading.service.MarketDataService;
import com.trading.service.TelegramChannelSender;
import com.trading.webull.WebullV3Client;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Clock;
import java.util.HexFormat;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Mutually exclusive with the broker monitor. No order client is passed to the simulator. */
@Component
@ConditionalOnExpression("'${broker.provider:webull}' == 'webull' && !${app.option-execution.enabled:false}")
final class PaperMonitor {
    private static final org.slf4j.Logger log=LoggerFactory.getLogger(PaperMonitor.class);
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(r->{
        var thread=new Thread(r,"options-paper");
        thread.setDaemon(true);
        return thread;
    });
    private final PaperMain engine;

    PaperMonitor(Environment env, MarketDataService stocks, OptionBarDataManager options,
                 OptionContractService contracts, WebullV3Client client, TelegramChannelSender telegram) {
        var directory=Path.of(env.getRequiredProperty("app.option-execution.paper-journal"));
        if(!directory.isAbsolute()) throw new IllegalArgumentException("Use an absolute paper journal path");
        var chat=env.getProperty("app.option-execution.telegram-chat-id","").trim();
        var market=new OptionMarketData(stocks,options,contracts,client);
        engine=new PaperMain(Clock.systemUTC(),directory,market,new ObjectMapper(),
                message->send(directory,chat,telegram,message));
        engine.rules=OptionSessionPolicy.read(env);
    }

    PaperMain engine() { return engine; }

    static boolean send(Path directory,String chat,TelegramChannelSender telegram,String message) {
        if(chat.isBlank() || !message.startsWith("PAPER ")) return false;
        try {
            var pin=Files.readString(directory.resolve("channel.sha256")).trim();
            var digest=MessageDigest.getInstance("SHA-256").digest(chat.getBytes(StandardCharsets.UTF_8));
            if(!pin.equals(HexFormat.of().formatHex(digest))) return false;
            return telegram.sendConfirmed(chat,message);
        } catch(IOException | NoSuchAlgorithmException unavailable) {
            return false; // Keep the message in the existing journal outbox.
        }
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    void start() {
        worker.scheduleWithFixedDelay(()->{
            try { engine.poll(); }
            catch(Exception failure) {
                log.warn("Paper cycle failed ({}), retrying on the next check",failure.getClass().getSimpleName());
            }
        },0,2,TimeUnit.SECONDS);
    }
    @jakarta.annotation.PreDestroy void stop() { worker.shutdown(); }
}
