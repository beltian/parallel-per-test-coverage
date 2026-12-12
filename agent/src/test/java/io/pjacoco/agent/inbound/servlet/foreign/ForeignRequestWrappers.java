package io.pjacoco.agent.inbound.servlet.foreign;

import java.util.Map;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;

/**
 * Lives in a different package from {@code io.pjacoco.agent.inbound.servlet.ServletAdvice} so
 * package-private and anonymous {@link HttpServletRequestWrapper} subclasses actually fail with
 * {@link IllegalAccessException} if {@code ServletAdvice} invokes {@code getHeader} via the
 * concrete subclass instead of the public {@link HttpServletRequest} interface.
 */
public final class ForeignRequestWrappers {

    private ForeignRequestWrappers() {}

    static final class PackagePrivateWrapper extends HttpServletRequestWrapper {
        private final Map<String, String> headers;

        PackagePrivateWrapper(HttpServletRequest delegate, Map<String, String> headers) {
            super(delegate);
            this.headers = headers;
        }

        @Override
        public String getHeader(String name) {
            return headers.get(name);
        }
    }

    public static HttpServletRequest packagePrivate(
            HttpServletRequest delegate, Map<String, String> headers) {
        return new PackagePrivateWrapper(delegate, headers);
    }

    public static HttpServletRequest anonymous(
            HttpServletRequest delegate, final Map<String, String> headers) {
        return new HttpServletRequestWrapper(delegate) {
            @Override
            public String getHeader(String name) {
                return headers.get(name);
            }
        };
    }
}
