package com.trading.api;

import com.trading.model.Candle;
import com.trading.service.BarDataManager;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
public class ViewerCacheController {
    private final BarDataManager cache;

    public ViewerCacheController(BarDataManager cache) { this.cache = cache; }

    @GetMapping("/api/viewer-cache/{ticker}/{frame}")
    public ResponseEntity<List<Candle>> snapshot(@PathVariable String ticker, @PathVariable String frame,
                                                 HttpServletRequest request) {
        if (!"127.0.0.1".equals(request.getRemoteAddr()) || !"127.0.0.1".equals(request.getServerName())
                || request.getHeader("X-Forwarded-For") != null || !"snapshot".equals(request.getHeader("X-Viewer")))
            return ResponseEntity.status(403).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(cache.peekCurrent(ticker, frame));
    }
}
