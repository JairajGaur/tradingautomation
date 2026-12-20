package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.env.Environment;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/options/journal")
@ConditionalOnExpression("'${broker.provider:webull}' == 'webull'")
final class OptionJournalController {
    private final String token,mode;
    private final Path active,live;
    private final JournalSettings settings;
    private final NotificationControl notificationControl;
    private final ObjectMapper json=new ObjectMapper();

    OptionJournalController(Environment env,Optional<OptionExecutionController> execution,
                            Optional<PaperMonitor> paper,OptionSessionPolicy policy) throws IOException {
        token=env.getProperty("app.option-execution.token","");
        mode=execution.isPresent()?env.getRequiredProperty("app.option-execution.routing").toUpperCase(Locale.ROOT):"PAPER";
        String account=env.getProperty("broker.webull.api.account-id","");
        Path base=Path.of(env.getProperty("app.option-execution.journal",""));
        live=base.isAbsolute() && account.matches("[a-zA-Z0-9_-]+")
                ? OptionExecution.journalDirectory(base,OptionExecution.Routing.LIVE,account) : null;
        active=switch(mode) {
            case "PAPER" -> Path.of(env.getRequiredProperty("app.option-execution.paper-journal"));
            case "LIVE" -> live;
            case "SANDBOX" -> live==null?null:OptionExecution.journalDirectory(base,OptionExecution.Routing.SANDBOX,account);
            default -> null;
        };
        settings=active==null?null:new JournalSettings(env,active,
                execution.<OptionEngine>map(OptionExecutionController::execution).orElseGet(()->paper.orElseThrow().engine()),policy);
        Path notifDir = active!=null ? active : (live!=null ? live : null);
        notificationControl = notifDir!=null ? new NotificationControl(notifDir) : null;
    }

    @ModelAttribute
    void protect(HttpServletRequest req,HttpServletResponse res) throws IOException {
        res.setHeader("Cache-Control","private, no-store");
        res.setHeader("X-Frame-Options","DENY");
        res.setHeader("X-Content-Type-Options","nosniff");
        res.setHeader("Referrer-Policy","no-referrer");
        var host=req.getHeader("Host");
        if(host==null || !host.matches("(localhost|127[.]0[.]0[.]1|\\[::1\\])(:[0-9]+)?")
                || !InetAddress.getByName(req.getRemoteAddr()).isLoopbackAddress()
                || token.isBlank() || token.length()<32)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        String origin=req.getHeader("Origin");
        if((origin!=null && !origin.equals(req.getScheme()+"://"+host))
                || ("PUT".equals(req.getMethod()) && (origin==null || !"1".equals(req.getHeader("X-Journal-Edit")))))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        String expected="Basic "+Base64.getEncoder().encodeToString(("journal:"+token).getBytes(StandardCharsets.UTF_8));
        if(!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                Objects.toString(req.getHeader("Authorization"),"").getBytes(StandardCharsets.US_ASCII))) {
            res.setHeader("WWW-Authenticate","Basic realm=\"Local options journal\"");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    /** Exposed so AlertEngine can check runtime notification switches. */
    public NotificationControl notificationControl() { return notificationControl; }

    /** Publish NotificationControl as a Spring bean so AlertEngine can inject it. */
    @org.springframework.context.annotation.Bean
    public NotificationControl notificationControlBean() { return notificationControl; }

    @GetMapping(produces=MediaType.TEXT_HTML_VALUE)
    String page(@RequestParam(defaultValue="live") String report,HttpServletResponse res) throws IOException {
        boolean showLive="live".equals(report);
        if(!showLive && !"active".equals(report)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var nonce=UUID.randomUUID().toString();
        res.setHeader("Content-Security-Policy","default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-"
                +nonce+"'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
        var path=showLive?live:active;
        String source=showLive?"LIVE":mode;
        String body;
        if(path==null) body=JournalPage.empty(source,"No account journal configured.");
        else {
            var file=path.resolve("session.json");
            if(Files.notExists(file)) body=JournalPage.empty(source,"No saved session yet.");
            else {
                var state=json.readValue(Files.readAllBytes(file),OptionLedger.State.class);
                if(!source.equals(state.mode) || state.date==null) throw new ResponseStatusException(HttpStatus.CONFLICT);
                body=JournalPage.render(state,Files.getLastModifiedTime(file).toInstant());
            }
        }
        return JournalPage.decorate(body,mode,settings==null?null:settings.view(),
                notificationControl==null?null:notificationControl.view(),nonce);
    }

    @PutMapping(path="/paper-entries",consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void switchPaper(@RequestBody JournalSettings.Switch request) throws IOException {
        if(settings==null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        settings.switchPaper(request);
    }

    @PutMapping(path="/live-entries",consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void switchEntries(@RequestBody JournalSettings.Switch request) throws IOException {
        if(settings==null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        settings.switchEntries(request);
    }

    @PutMapping(path="/settings",consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void save(@RequestBody JournalSettings.Update update) throws IOException {
        if(settings==null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        settings.save(update);
    }

    @PutMapping(path="/notifications",consumes=MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void saveNotifications(@RequestBody NotificationControl.Update update) throws IOException {
        if(notificationControl==null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        notificationControl.save(update);
    }
}
