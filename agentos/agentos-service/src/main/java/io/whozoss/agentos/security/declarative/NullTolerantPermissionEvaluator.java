package io.whozoss.agentos.security.declarative;

import java.io.Serializable;

import org.jspecify.annotations.Nullable;
import org.springframework.security.access.PermissionEvaluator;
import org.springframework.security.core.Authentication;

/**
 * Bridges Spring Security's {@link PermissionEvaluator} contract to null-tolerant checks.
 *
 * <p>Spring Security 7 declares {@code targetId} non-null, yet SpEL hands over whatever the expression
 * evaluates to: {@code hasPermission(#resource.namespaceId, 'Namespace', 'WRITE')} passes {@code null} for a
 * platform-scoped resource, which is a legitimate request (a super-admin may write platform configs).
 * A Kotlin override with a non-null parameter would fail its generated null check before any permission
 * logic runs; this Java interface forwards the raw values to explicitly nullable methods instead, so the
 * Kotlin implementation keeps strict null-safety everywhere else.
 *
 * <p>It is an interface, not a base class: the two {@code hasPermission} entry points are default methods,
 * annotated {@code @Nullable} (widening a parameter's nullness in an override is safe) so callers, tests
 * included, can exercise the null paths without casts. Implementations only provide the two checks. The
 * checks keep their own names because Kotlin cannot override {@code hasPermission} with nullable parameters
 * against Spring Security 7's JSpecify annotations.
 */
public interface NullTolerantPermissionEvaluator extends PermissionEvaluator {

    @Override
    default boolean hasPermission(
            @Nullable Authentication authentication,
            @Nullable Serializable targetId,
            @Nullable String targetType,
            @Nullable Object permission) {
        return checkPermission(authentication, targetId, targetType, permission);
    }

    @Override
    default boolean hasPermission(
            @Nullable Authentication authentication,
            @Nullable Object targetDomainObject,
            @Nullable Object permission) {
        return checkDomainObjectPermission(authentication, targetDomainObject, permission);
    }

    boolean checkPermission(
            @Nullable Authentication authentication,
            @Nullable Serializable targetId,
            @Nullable String targetType,
            @Nullable Object permission);

    boolean checkDomainObjectPermission(
            @Nullable Authentication authentication,
            @Nullable Object targetDomainObject,
            @Nullable Object permission);
}
