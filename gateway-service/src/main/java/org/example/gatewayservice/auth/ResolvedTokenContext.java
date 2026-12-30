package org.example.gatewayservice.auth;

import org.jspecify.annotations.Nullable;

public final class ResolvedTokenContext {

    private static final ThreadLocal<InternalToken> HOLDER = new ThreadLocal<>();

    private ResolvedTokenContext() {
    }

    public static void set(InternalToken token) {
        HOLDER.set(token);
    }

    public static @Nullable InternalToken get() {
        return HOLDER.get();
    }

    public static void clear() {
        HOLDER.remove();
    }

}
