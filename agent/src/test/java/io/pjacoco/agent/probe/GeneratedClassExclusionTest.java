package io.pjacoco.agent.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pjacoco.agent.AgentOptions;
import io.pjacoco.agent.observability.AgentLog;
import io.pjacoco.agent.observability.Metrics;
import io.pjacoco.agent.probe.ProbeInstrumentation.JacocoTransformer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import org.jacoco.core.instr.Instrumenter;
import org.jacoco.core.runtime.LoggerRuntime;
import org.junit.jupiter.api.Test;

/**
 * Issue #3: Spring CGLIB / Hibernate proxy classes are excluded by default, so a test's exec no longer
 * carries class ids that no source class can match. The default is merged with the user's
 * {@code excludes=} and can be switched off with {@code excludeGenerated=false}.
 */
class GeneratedClassExclusionTest {

    private static JacocoTransformer transformer(String opts) {
        return new JacocoTransformer(new Instrumenter(new LoggerRuntime()), AgentOptions.parse(opts),
                new Metrics(), new AgentLog());
    }

    private static byte[] classBytes() throws IOException {
        try (InputStream in = GeneratedClassExclusionTest.class.getResourceAsStream(
                "/io/pjacoco/agent/probe/WarmupTarget.class")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    private static byte[] transform(String opts, String internalName) throws Exception {
        return transformer(opts).transform(GeneratedClassExclusionTest.class.getClassLoader(),
                internalName, null, null, classBytes());
    }

    @Test
    void springAndHibernateProxiesAreNotInstrumentedByDefault() throws Exception {
        assertNull(transform("includes=com.acme.*", "com/acme/OrderService$$SpringCGLIB$$0"));
        assertNull(transform("includes=com.acme.*", "com/acme/OrderService$$EnhancerBySpringCGLIB$$1a2b3c"));
        assertNull(transform("includes=com.acme.*", "com/acme/OrderService$$FastClassBySpringCGLIB$$9f"));
        assertNull(transform("includes=com.acme.*", "com/acme/Order$HibernateProxy$Xyz12"));
        assertNotNull(transform("includes=com.acme.*", "com/acme/OrderService"), "the real class is still instrumented");
    }

    @Test
    void userExcludesAreMergedWithTheDefault() throws Exception {
        assertNull(transform("includes=com.acme.*,excludes=com.acme.Legacy*", "com/acme/LegacyDao"));
        assertNull(transform("includes=com.acme.*,excludes=com.acme.Legacy*", "com/acme/OrderService$$SpringCGLIB$$0"));
        AgentOptions o = AgentOptions.parse("excludes=com.acme.Legacy*");
        assertTrue(o.excludes().startsWith("com.acme.Legacy*:"), o.excludes());
        assertEquals("com.acme.Legacy*", o.userExcludes());
    }

    @Test
    void excludeGeneratedFalseRestoresTheOldBehaviour() throws Exception {
        assertNotNull(transform("includes=com.acme.*,excludeGenerated=false", "com/acme/OrderService$$SpringCGLIB$$0"));
        AgentOptions o = AgentOptions.parse("excludeGenerated=false");
        assertFalse(o.excludeGenerated());
        assertEquals("", o.excludes());
        assertTrue(AgentOptions.parse("excludeGenerated=false").parseWarnings().isEmpty());
    }
}
