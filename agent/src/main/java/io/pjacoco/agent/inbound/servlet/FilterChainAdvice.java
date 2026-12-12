package io.pjacoco.agent.inbound.servlet;

import net.bytebuddy.asm.Advice;

/**
 * Body-only ByteBuddy advice woven into {@code FilterChain#doFilter(ServletRequest,ServletResponse)}
 * implementations across both {@code javax.servlet} and {@code jakarta.servlet} namespaces.
 *
 * <p>Delegates to {@link ServletAdvice#enterFilterChain(Object)} and
 * {@link ServletAdvice#exitRequest()}, sharing the per-thread re-entrancy frame with
 * {@link ServletAdvice} so pre-filter, servlet, post-filter, and early-return (e.g. 401/403)
 * filter code are all attributed to the same per-test store.
 */
public final class FilterChainAdvice {

    private FilterChainAdvice() {}

    @Advice.OnMethodEnter(suppress = Throwable.class)
    static void enter(@Advice.Argument(0) Object request) {
        ServletAdvice.enterFilterChain(request);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    static void exit() {
        ServletAdvice.exitRequest();
    }
}
