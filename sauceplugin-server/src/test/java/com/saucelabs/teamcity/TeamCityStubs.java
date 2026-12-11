package com.saucelabs.teamcity;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Map;

/**
 * Stand-ins for TeamCity's server interfaces, for tests that run the plugin without a TeamCity server.
 */
public final class TeamCityStubs {

    private TeamCityStubs() {
    }

    /**
     * A stand-in for a TeamCity interface: returns the given answers by method name, other interfaces' stand-ins
     * for methods returning an interface, and null/0/false otherwise.
     */
    @SuppressWarnings("unchecked")
    public static <T> T stub(Class<T> type, Map<String, ?> answers) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (answers.containsKey(method.getName())) {
                return answers.get(method.getName());
            }
            Class<?> returnType = method.getReturnType();
            if (returnType.isInterface()) {
                return stub(returnType, Collections.emptyMap());
            }
            if (returnType == boolean.class) {
                return false;
            }
            if (returnType.isPrimitive() && returnType != void.class) {
                return returnType == long.class ? 0L : returnType == double.class ? 0d : returnType == float.class ? 0f : 0;
            }
            return null;
        });
    }
}
