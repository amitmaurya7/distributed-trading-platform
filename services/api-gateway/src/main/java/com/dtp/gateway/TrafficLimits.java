package com.dtp.gateway;

import com.dtp.gateway.PublicRoutes.Budget;
import io.netty.util.NetUtil;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
final class TrafficLimits {
    // Fixed memory even if every request arrives from a different address.
    private final int[][] counts = new int[Budget.values().length][4096];
    private final EdgeSettings settings;
    private long window = System.nanoTime();

    TrafficLimits(EdgeSettings settings) {
        this.settings = settings;
    }

    String client(String peer, String forwarded) {
        if (settings.trustedProxies().contains(peer) && forwarded != null && EdgeSettings.literal(forwarded)) {
            return NetUtil.createInetAddressFromIpAddressString(forwarded).getHostAddress();
        }
        return peer;
    }

    synchronized int retrySeconds(Budget budget, String address, long now) {
        long elapsed = TimeUnit.NANOSECONDS.toSeconds(now - window);
        if (elapsed >= 60) {
            for (var group : counts) {
                java.util.Arrays.fill(group, 0);
            }
            window = now;
            elapsed = 0;
        }
        int limit = switch (budget) {
            case AUTH -> settings.authLimit();
            case MARKET -> settings.marketLimit();
            case READ -> settings.readLimit();
            case WRITE -> settings.writeLimit();
        };
        int[] group = counts[budget.ordinal()];
        int slot = Math.floorMod(address.hashCode(), group.length);
        if (group[slot] >= limit) {
            return 60 - (int) elapsed;
        }
        group[slot]++;
        return 0;
    }
}
