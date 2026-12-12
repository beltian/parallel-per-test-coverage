package io.pjacoco.agent.inbound.servlet;

import static net.bytebuddy.matcher.ElementMatchers.declaresMethod;
import static net.bytebuddy.matcher.ElementMatchers.failSafe;
import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isBridge;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import io.pjacoco.agent.inbound.InboundActivator;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.store.TestStoreRegistry;
import java.lang.instrument.Instrumentation;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Servlet inbound activator: advises both {@code HttpServlet#service(ServletRequest,ServletResponse)}
 * and {@code FilterChain#doFilter(ServletRequest,ServletResponse)} across the {@code javax.servlet}
 * (Servlet &le;4 / Spring Boot 2) and {@code jakarta.servlet} (Servlet 5+ / Spring Boot 3–4)
 * namespaces.
 *
 * <p>{@code FilterChain} weaving covers servlet filters (e.g. Spring Security /
 * {@code JwtAuthenticationFilter}, pre/post filter logic, and early 401/403 short-circuits that
 * never reach a servlet), while {@code HttpServlet#service} remains installed for filter-less
 * servlet dispatches (e.g. Jetty with zero filters) and deferred tracer-mode fallback. Both hooks
 * share {@link ServletAdvice}'s per-thread re-entrancy frame.
 */
public final class ServletInboundActivator implements InboundActivator {

    private final AgentLog log;

    public ServletInboundActivator(TestStoreRegistry registry, Metrics metrics, AgentLog log) {
        ServletAdvice.registry = registry;   // bind the statics the woven advice reads
        ServletAdvice.metrics  = metrics;
        ServletAdvice.log      = log;
        this.log = log;
    }

    @Override
    public void install(Instrumentation inst) {
        ElementMatcher.Junction<TypeDescription> servletRequest =
                named("javax.servlet.ServletRequest").or(named("jakarta.servlet.ServletRequest"));
        ElementMatcher.Junction<TypeDescription> servletResponse =
                named("javax.servlet.ServletResponse").or(named("jakarta.servlet.ServletResponse"));

        // 1. HttpServlet#service(ServletRequest,ServletResponse) — exact type match, O(1).
        new AgentBuilder.Default()
                .disableClassFormatChanges()                    // body-only advice: no member changes
                .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .type(named("javax.servlet.http.HttpServlet")
                        .or(named("jakarta.servlet.http.HttpServlet")))
                .transform((builder, type, classLoader, module, pd) -> builder.visit(
                        Advice.to(ServletAdvice.class).on(
                                named("service")
                                        .and(takesArguments(2))
                                        .and(takesArgument(0, servletRequest))
                                        .and(takesArgument(1, servletResponse)))))
                .installOn(inst);

        // 2. FilterChain#doFilter(ServletRequest,ServletResponse) — isolated best-effort install
        //    so any container/classloader quirk can never disable the HttpServlet hook (REQ-003).
        //    Short-circuit on not(isInterface()) and declaresMethod(doFilter) BEFORE walking
        //    supertype hierarchies with hasSuperType so startup scanning stays cheap.
        ElementMatcher.Junction<MethodDescription> doFilterMethod =
                named("doFilter")
                        .and(not(isAbstract()))
                        .and(not(isBridge()))
                        .and(takesArguments(2))
                        .and(takesArgument(0, servletRequest))
                        .and(takesArgument(1, servletResponse));
        try {
            new AgentBuilder.Default()
                    .disableClassFormatChanges()
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .ignore(nameStartsWith("java.")
                            .or(nameStartsWith("jdk."))
                            .or(nameStartsWith("sun."))
                            .or(nameStartsWith("com.sun."))
                            .or(nameStartsWith("io.pjacoco."))
                            .or(nameStartsWith("org.jacoco."))
                            .or(nameStartsWith("net.bytebuddy."))
                            .or(nameStartsWith("org.objectweb.asm."))
                            .or(isSynthetic()))
                    .type(not(isInterface())
                            .and(failSafe(declaresMethod(doFilterMethod)))
                            .and(failSafe(hasSuperType(
                                    named("javax.servlet.FilterChain")
                                            .or(named("jakarta.servlet.FilterChain"))))))
                    .transform((builder, type, classLoader, module, pd) -> builder.visit(
                            Advice.to(FilterChainAdvice.class).on(doFilterMethod)))
                    .installOn(inst);
        } catch (Throwable t) {
            if (log != null) {
                log.warn("filter-chain",
                        "failed to install FilterChain advice (HttpServlet hook remains active): " + t);
            }
        }
    }
}
