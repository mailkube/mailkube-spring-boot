package com.mailkube.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.mailkube.Webhooks;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * The registration handshake, driven through a real context and a real {@code DispatcherServlet}.
 *
 * <p>Not MockMvc standalone, unlike {@code WebhookControllerTest}: the GET is registered on the
 * application's handler mapping once every controller is mapped, so what is under test includes
 * that registration, and a standalone setup builds a mapping of its own that never sees it.
 * {@code @EnableWebMvc} rather than Boot's MVC auto-configuration, because Boot 4 moved that class
 * to another jar and this suite runs on both lines.
 *
 * <p>Responses are asserted with AssertJ rather than MockMvc's content matchers, which need Hamcrest
 * on the test classpath.
 */
class WebhookHandshakeTest {

    private static final String PATH = "/mailkube/webhook";

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MailkubeAutoConfiguration.class))
            .withUserConfiguration(Mvc.class)
            .withPropertyValues("mailkube.webhook.enabled=true");

    private static MockHttpServletRequestBuilder probe(String mode, String challenge) {
        MockHttpServletRequestBuilder request = get(PATH);
        if (mode != null) {
            request.queryParam("hub.mode", mode);
        }
        if (challenge != null) {
            request.queryParam("hub.challenge", challenge);
        }
        return request;
    }

    private static MockHttpServletResponse perform(AssertableWebApplicationContext context, RequestBuilder request)
            throws Exception {
        return MockMvcBuilders.webAppContextSetup(context)
                .build()
                .perform(request)
                .andReturn()
                .getResponse();
    }

    @Test
    void echoesTheChallengeWithNoSigningSecretConfigured() {
        // mailkube shows the signing secret only after registration succeeds, so the probe comes
        // first and cannot depend on it. No secret property is set anywhere in this runner.
        runner.run(context -> {
            assertThat(context.getBean(MailkubeProperties.class).getWebhook().getSecret())
                    .isNull();

            MockHttpServletResponse response = perform(context, probe("subscribe", "a1b2c3"));

            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).isEqualTo("a1b2c3");
        });
    }

    @Test
    void answersInPlainTextEncodedAsUtf8() {
        runner.run(context -> assertThat(
                        perform(context, probe("subscribe", "a1b2c3")).getContentType())
                .isEqualTo("text/plain;charset=UTF-8"));
    }

    static Stream<String[]> malformedProbes() {
        return Stream.of(
                new String[] {null, null},
                new String[] {"unsubscribe", "a1b2c3"},
                new String[] {"subscribe", null},
                new String[] {"subscribe", ""},
                new String[] {"subscribe", "x".repeat(257)},
                new String[] {null, "a1b2c3"});
    }

    @ParameterizedTest
    @MethodSource("malformedProbes")
    void refusesAnythingButAWellFormedHandshake(String mode, String challenge) {
        runner.run(context -> {
            MockHttpServletResponse response = perform(context, probe(mode, challenge));

            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(response.getContentType()).isEqualTo("text/plain;charset=UTF-8");
            assertThat(response.getContentAsString()).isEqualTo("bad handshake");
        });
    }

    @Test
    void echoesAChallengeOfExactly256Characters() {
        String challenge = "x".repeat(256);

        runner.run(context -> {
            MockHttpServletResponse response = perform(context, probe("subscribe", challenge));

            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).isEqualTo(challenge);
        });
    }

    @Test
    void answersOnTheConfiguredPath() {
        // The GET resolves the same placeholder as the POST, so moving the endpoint moves both.
        runner.withPropertyValues("mailkube.webhook.path=/hooks/mailkube").run(context -> {
            MockHttpServletResponse moved = perform(
                    context,
                    get("/hooks/mailkube").queryParam("hub.mode", "subscribe").queryParam("hub.challenge", "a1b2c3"));

            assertThat(moved.getStatus()).isEqualTo(200);
            assertThat(moved.getContentAsString()).isEqualTo("a1b2c3");
            assertThat(perform(context, probe("subscribe", "a1b2c3")).getStatus())
                    .isEqualTo(404);
        });
    }

    @Test
    void backsOffWhenTheApplicationAlreadyMapsTheHandshakeItself() {
        // The docs used to tell users to map this GET themselves. Two handlers for one GET
        // mapping fail the context with "Ambiguous mapping", so registering ours regardless would
        // stop every such application from starting on upgrade. The application's own handler
        // wins, as an application's own MailSender does.
        runner.withUserConfiguration(OwnGetHandshake.class).run(context -> {
            assertThat(context).hasNotFailed();

            MockHttpServletResponse response = perform(context, probe("subscribe", "a1b2c3"));

            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).isEqualTo("own");
        });
    }

    @Test
    void backsOffWhenTheApplicationMapsThePathForEveryMethod() {
        // A @RequestMapping with no method also answers GET, so it counts as the application's
        // own handshake too.
        runner.withUserConfiguration(OwnAnyMethodHandshake.class).run(context -> {
            assertThat(context).hasNotFailed();

            assertThat(perform(context, probe("subscribe", "a1b2c3")).getContentAsString())
                    .isEqualTo("own");
        });
    }

    @Test
    void stillAnswersWhenTheApplicationMapsGetOnAnotherPath() {
        runner.withUserConfiguration(OwnUnrelatedGet.class)
                .run(context -> assertThat(
                                perform(context, probe("subscribe", "a1b2c3")).getContentAsString())
                        .isEqualTo("a1b2c3"));
    }

    @Test
    void findsTheApplicationsMappingByNameBesideASecondOneOfTheSameType() {
        // The actuator adds a second RequestMappingHandlerMapping that serves only endpoint
        // controllers. Looking the mapping up by type would then find two and register nothing.
        runner.withUserConfiguration(SecondMapping.class).run(context -> {
            assertThat(context.getBeansOfType(RequestMappingHandlerMapping.class))
                    .hasSizeGreaterThan(1);

            assertThat(perform(context, probe("subscribe", "a1b2c3")).getContentAsString())
                    .isEqualTo("a1b2c3");
        });
    }

    @Test
    void leavesTheDeliveryPathAsItWas() {
        // The GET is registered beside the POST on the same path, and must not shadow it.
        byte[] payload = "{\"type\":\"email.delivered\",\"created_at\":\"2026-01-01T00:00:00Z\",\"data\":{}}"
                .getBytes(StandardCharsets.UTF_8);
        String id = "evt_1";
        String timestamp = Instant.now().toString();

        runner.withPropertyValues("mailkube.webhook.secret=whsec_test").run(context -> {
            MockHttpServletResponse signed = perform(
                    context,
                    post(PATH)
                            .content(payload)
                            .header("X-Webhook-Id", id)
                            .header("X-Webhook-Ts", timestamp)
                            .header("X-Webhook-Sig", Webhooks.sign(id, timestamp, payload, "whsec_test")));

            assertThat(signed.getStatus()).isEqualTo(204);
            assertThat(perform(context, post(PATH).content(payload)).getStatus())
                    .isEqualTo(400);
        });
    }

    @Test
    void stillRefusesADeliveryWhenNoSecretIsConfigured() {
        // The handshake needs no secret; a delivery still does, and still says so with a 500.
        runner.run(context -> assertThat(
                        perform(context, post(PATH).content("{}")).getStatus())
                .isEqualTo(500));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Mvc {}

    @Configuration(proxyBeanMethods = false)
    static class SecondMapping {
        @Bean
        RequestMappingHandlerMapping endpointHandlerMapping() {
            return new RequestMappingHandlerMapping();
        }
    }

    @RestController
    static class OwnGetHandshake {
        @GetMapping(path = "${mailkube.webhook.path:/mailkube/webhook}")
        String handshake() {
            return "own";
        }
    }

    @RestController
    static class OwnAnyMethodHandshake {
        @RequestMapping(path = PATH)
        String handshake() {
            return "own";
        }
    }

    @RestController
    static class OwnUnrelatedGet {
        @GetMapping(path = "/health")
        String health() {
            return "up";
        }
    }
}
