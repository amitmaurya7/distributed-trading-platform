package com.dtp.gateway;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

final class PublicRoutes {
    static final String TARGET = PublicRoutes.class.getName() + ".target";
    enum Budget { AUTH, MARKET, READ, WRITE }

    record Route(String target, Budget budget, Pattern path) {
        Route(String target, Budget budget, String expression) {
            this(target, budget, Pattern.compile("/api/v1/" + expression));
        }
    }

    private static final String ID = "[0-9]{1,19}";
    private static final String SYMBOL = "[A-Za-z0-9][A-Za-z0-9.&_-]{0,29}";
    private static final List<Route> POST = List.of(
            new Route("user", Budget.AUTH, "(users/register|auth/login)"),
            new Route("account", Budget.WRITE, "accounts(/" + ID + "/(deposit|withdraw))?"),
            new Route("order", Budget.WRITE, "orders(/" + ID + "/cancel)?"));
    private static final List<Route> GET = List.of(
            new Route("user", Budget.READ, "users/me"),
            new Route("market", Budget.MARKET, "instruments(/" + ID + "|/symbol/" + SYMBOL + ")?"),
            new Route("market", Budget.MARKET, "market/quotes/" + SYMBOL),
            new Route("account", Budget.READ, "accounts/(me|" + ID + "(/transactions)?)"),
            new Route("order", Budget.READ, "(orders|trades)/(me|" + ID + ")"),
            new Route("portfolio", Budget.READ, "portfolio/(me|accounts/" + ID + ")(/summary)?"),
            new Route("portfolio", Budget.READ, "portfolio/accounts/" + ID + "/holdings/" + ID));

    static Optional<Route> match(String method, String rawPath) {
        List<Route> routes = switch (method) {
            case "GET" -> GET;
            case "POST" -> POST;
            default -> List.of();
        };
        return routes.stream().filter(route -> route.path().matcher(rawPath).matches()).findFirst();
    }
}
