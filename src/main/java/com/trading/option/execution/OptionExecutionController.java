package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.config.AppProperties;
import com.trading.option.OptionBarDataManager;
import com.trading.option.OptionContractService;
import com.trading.service.*;
import com.trading.webull.WebullApiProperties;
import com.trading.webull.WebullV3Client;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;

@RestController
@RequestMapping("/api/options/execution")
@ConditionalOnExpression("'${broker.provider:webull}' == 'webull' && ${app.option-execution.enabled:false}")
@EnableConfigurationProperties({OptionExecution.Settings.class, OptionAutomation.class})
public class OptionExecutionController {
    private final OptionExecution service;
    private final OptionExecution.Settings settings;

    public OptionExecutionController(OptionExecution.Settings settings, WebullApiProperties api, AppProperties app,
             WebullV3Client client, OptionContractService contracts, MarketDataService stocks,
             OptionBarDataManager premiums, MarketHoursGuard hours, RiskManager risk, ObjectMapper mapper) {
        this.settings = settings;
        service = new OptionExecution(settings,api,app,client,contracts,stocks,premiums,hours,risk,mapper,Clock.systemUTC());
    }

    @org.springframework.beans.factory.annotation.Autowired
    void configure(OptionAutomation settings) {
        service.configure(settings);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void telegram(com.trading.service.TelegramChannelSender sender,
                  @org.springframework.beans.factory.annotation.Value("${app.option-execution.telegram-chat-id:}") String chat) {
        if (!chat.isBlank()) service.deliver=message->sender.send(chat,message);
    }

    @org.springframework.beans.factory.annotation.Value("${app.option-execution.ema20-entry:false}")
    void setEma20Entry(boolean enabled) { service.ema20Entry=enabled; }

    @org.springframework.beans.factory.annotation.Autowired
    void policy(org.springframework.core.env.Environment env) { service.rules=OptionSessionPolicy.read(env); }

    OptionExecution execution() { return service; }

    @PostMapping("/halt")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void halt() throws IOException { service.halt(); }

    @GetMapping("/session")
    public OptionExecution.Summary summary() throws IOException { return service.summary(); }

    @ModelAttribute
    void authorize(HttpServletRequest request) throws IOException {
        var key = settings.token();
        var header = request.getHeader("Authorization");
        if (key == null || key.isBlank() || key.length() < 32 || header == null
                || !InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()
                || !MessageDigest.isEqual(("Bearer "+key).getBytes(StandardCharsets.UTF_8),header.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    public record Entry(String symbol, BigDecimal limit) {}

    @PostMapping("/preview")
    public OptionPlan preview(@RequestBody Entry entry) {
        return service.preview(entry.symbol(),entry.limit());
    }

    @PostMapping("/brackets")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public synchronized WebullOptionOrders.Ticket submit(@RequestBody Entry entry) throws IOException {
        return service.submit(entry.symbol(),entry.limit());
    }

    @GetMapping("/brackets/{symbol}")
    public OptionExecution.Status status(@PathVariable String symbol) throws IOException {
        return service.status(symbol);
    }

    @PostMapping("/brackets/{symbol}/tighten")
    public synchronized WebullOptionOrders.Snapshot tighten(@PathVariable String symbol) throws IOException {
        return service.tighten(symbol);
    }

    @PostMapping("/brackets/{symbol}/cancel-entry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public synchronized void cancel(@PathVariable String symbol) throws IOException {
        service.cancel(symbol);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    String invalid() { return "Invalid contract, direction, strike or price"; }

    @ExceptionHandler({IllegalStateException.class, IOException.class})
    @ResponseStatus(HttpStatus.CONFLICT)
    String blocked() { return "Blocked or unconfirmed. Check the local ticket and broker before any further action."; }
}
