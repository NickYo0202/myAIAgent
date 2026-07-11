package com.example.agentplatform.config.chat;

import com.example.agentplatform.common.auth.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;

public final class CurrentUserExchange {
    public static final String ATTRIBUTE = CurrentUserExchange.class.getName() + ".currentUser";

    private CurrentUserExchange() {
    }

    public static void put(ServerWebExchange exchange, CurrentUser currentUser) {
        exchange.getAttributes().put(ATTRIBUTE, currentUser);
    }

    public static CurrentUser required(ServerWebExchange exchange) {
        Object value = exchange.getAttribute(ATTRIBUTE);
        if (value instanceof CurrentUser currentUser) {
            return currentUser;
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "missing current user");
    }
}
