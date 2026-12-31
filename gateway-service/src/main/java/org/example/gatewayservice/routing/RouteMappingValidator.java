package org.example.gatewayservice.routing;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.List;

/**
 * Refuses to start the gateway while a controller path has no audience in {@code gateway.routes}. Such an endpoint
 * would answer 404 to everyone, so the mistake should surface at deployment and not as a client's bug report.
 */
@Component
public class RouteMappingValidator implements SmartInitializingSingleton {

    private final RequestMappingHandlerMapping handlerMapping;
    private final RouteAudienceResolver routeAudienceResolver;

    public RouteMappingValidator(@Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping handlerMapping,
                                 RouteAudienceResolver routeAudienceResolver) {
        this.handlerMapping = handlerMapping;
        this.routeAudienceResolver = routeAudienceResolver;
    }

    @Override
    public void afterSingletonsInstantiated() {
        List<String> unmapped = handlerMapping.getHandlerMethods().entrySet().stream()
                // Spring Boot's own /error endpoint, reached by internal dispatch and never routed downstream
                .filter(handler -> !ErrorController.class.isAssignableFrom(handler.getValue().getBeanType()))
                .flatMap(handler -> handler.getKey().getPatternValues().stream())
                .filter(path -> routeAudienceResolver.audienceFor(path).isEmpty())
                .sorted()
                .toList();

        if (!unmapped.isEmpty())
            throw new IllegalStateException("Controller paths without an audience in gateway.routes: " + unmapped);
    }

}
