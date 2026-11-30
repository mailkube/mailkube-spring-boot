package com.mailkube.spring;

import java.lang.reflect.Method;
import java.util.Set;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Maps the registration handshake for GET on the webhook path, unless the application already does.
 *
 * <p><b>Registered here rather than with {@code @GetMapping}</b>, and that is the backward
 * compatibility this class exists for. Before the starter answered the probe, the documentation
 * told users to map {@code GET} on the same path themselves. Spring registers every annotated
 * handler in one pass and fails the context with "Ambiguous mapping" when two of them claim the same
 * mapping, so an annotated GET here would stop each of those applications from starting on upgrade.
 *
 * <p>Instead this runs once every singleton exists, when the application's handler mapping has
 * already mapped every controller, and asks it whether anything answers GET on the path. If
 * something does, the application's handler wins and this logs that the built-in one was skipped,
 * the way the auto-configuration backs off for an application's own {@code MailSender}. Otherwise it
 * maps {@link MailkubeWebhookController#handshake(String, String)}, which holds the rule.
 *
 * <p>The check compares the resolved path as written, so an application handler mapped through a
 * wildcard pattern that happens to cover the path is not seen and the two would coexist, with
 * Spring's own specificity ordering choosing between them. That is no regression: such an
 * application starts today and keeps starting.
 */
public class MailkubeWebhookHandshake implements SmartInitializingSingleton {

    private static final Log LOG = LogFactory.getLog(MailkubeWebhookHandshake.class);

    private static final Method HANDSHAKE =
            ReflectionUtils.findMethod(MailkubeWebhookController.class, "handshake", String.class, String.class);

    private final MailkubeWebhookController controller;
    private final ObjectProvider<RequestMappingHandlerMapping> mapping;
    private final String path;

    /**
     * Prepare the registration.
     *
     * @param controller the controller whose handshake method is mapped
     * @param mapping provides the application's annotated-controller mapping, read only once every
     *     singleton exists
     * @param path the webhook path, already resolved
     */
    public MailkubeWebhookHandshake(
            MailkubeWebhookController controller, ObjectProvider<RequestMappingHandlerMapping> mapping, String path) {
        this.controller = controller;
        this.mapping = mapping;
        this.path = path;
    }

    /**
     * Map the handshake, or leave the application's own handler in place.
     *
     * <p>A context with no Spring MVC handler mapping serves no controller at all, so there is
     * nothing to register on and this does nothing.
     */
    @Override
    public void afterSingletonsInstantiated() {
        RequestMappingHandlerMapping handlers = mapping.getIfAvailable();
        if (handlers == null) {
            return;
        }
        if (handlers.getHandlerMethods().keySet().stream().anyMatch(this::answersGet)) {
            LOG.info("GET " + path + " is mapped by the application, so this starter leaves the webhook"
                    + " registration handshake to that handler. Remove it to use the built-in one.");
            return;
        }
        RequestMappingInfo info = RequestMappingInfo.paths(path)
                .methods(RequestMethod.GET)
                .options(handlers.getBuilderConfiguration())
                .build();
        handlers.registerMapping(info, controller, HANDSHAKE);
    }

    private boolean answersGet(RequestMappingInfo info) {
        Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
        return info.getPatternValues().contains(path) && (methods.isEmpty() || methods.contains(RequestMethod.GET));
    }
}
