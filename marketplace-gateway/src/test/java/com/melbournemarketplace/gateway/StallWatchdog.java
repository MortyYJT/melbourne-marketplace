package com.melbournemarketplace.gateway;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.concurrent.*;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;

/**
 * Diagnostic for the unexplained CI stalls (GatewayAuthTests:126 and :157, 5 s, no gateway log
 * output): if a test request is still pending after the threshold, print every thread's full
 * stack once, so the next occurrence shows where the time goes.
 */
final class StallWatchdog {
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        var thread = new Thread(runnable, "stall-watchdog");
        thread.setDaemon(true);
        return thread;
    });

    private StallWatchdog() {}

    static ExchangeFilterFunction filter(Duration threshold) {
        return (request, next) -> {
            String label = request.method() + " " + request.url();
            ScheduledFuture<?> dump = TIMER.schedule(() -> dump(label, threshold), threshold.toMillis(), TimeUnit.MILLISECONDS);
            // doFinally fires when the response headers arrive, so this catches stalls before the
            // response starts, not while its body streams.
            return next.exchange(request).doFinally(signal -> dump.cancel(false));
        };
    }

    static void dump(String label, Duration threshold) {
        var out = new StringBuilder("GATEWAY-STALL-DUMP request still pending after ")
                .append(threshold.toMillis()).append(" ms: ").append(label).append('\n');
        for (var info : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
            out.append('"').append(info.getThreadName()).append("\" ").append(info.getThreadState());
            if (info.getLockName() != null) out.append(" on ").append(info.getLockName());
            if (info.getLockOwnerName() != null) out.append(" owned by ").append(info.getLockOwnerName());
            out.append('\n');
            for (var frame : info.getStackTrace()) out.append("    at ").append(frame).append('\n');
        }
        System.out.println(out);
    }
}
