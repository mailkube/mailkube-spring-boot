package com.mailkube.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.config.Customizer.withDefaults;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.mailkube.Webhooks;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * The webhook endpoint behind Spring Security, with the README's exemption applied by the application.
 *
 * <p>The starter never modifies an application's {@code SecurityFilterChain} (see
 * .rules/SPRING_BOOT_INTEGRATION.md), so the contract's "a delivery accepted with the framework's
 * protection enabled" is met by pinning the two lines the README tells the application to add. Spring
 * Security is a test dependency only: a consumer's classpath gains nothing.
 *
 * <p>{@code @EnableWebSecurity} rather than Boot's security auto-configuration, which Boot 4 moved to
 * another jar. With no {@code SecurityFilterChain} bean, {@code @EnableWebSecurity} builds the same
 * default chain Boot does: every request authenticated, form login, HTTP basic, CSRF on.
 */
class WebhookSecurityTest {

    private static final String PATH = "/mailkube/webhook";
    private static final String SECRET = "whsec_test";

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MailkubeAutoConfiguration.class))
            .withPropertyValues("mailkube.webhook.enabled=true");

    private static MockHttpServletResponse perform(AssertableWebApplicationContext context, RequestBuilder request)
            throws Exception {
        return MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build()
                .perform(request)
                .andReturn()
                .getResponse();
    }

    private static MockHttpServletRequestBuilder handshake() {
        return get(PATH).queryParam("hub.mode", "subscribe").queryParam("hub.challenge", "a1b2c3");
    }

    private static MockHttpServletRequestBuilder signedDelivery() {
        byte[] payload = "{\"type\":\"email.delivered\",\"created_at\":\"2026-01-01T00:00:00Z\",\"data\":{}}"
                .getBytes(StandardCharsets.UTF_8);
        String id = "evt_1";
        String timestamp = Instant.now().toString();
        return post(PATH)
                .content(payload)
                .header("X-Webhook-Id", id)
                .header("X-Webhook-Ts", timestamp)
                .header("X-Webhook-Sig", Webhooks.sign(id, timestamp, payload, SECRET));
    }

    @Test
    void answersTheHandshakeWithTheReadmeExemptionAndNoSecret() {
        runner.withUserConfiguration(ReadmeExemption.class).run(context -> {
            MockHttpServletResponse response = perform(context, handshake());

            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).isEqualTo("a1b2c3");
        });
    }

    @Test
    void acceptsASignedDeliveryWithCsrfProtectionOn() {
        runner.withUserConfiguration(ReadmeExemption.class)
                .withPropertyValues("mailkube.webhook.secret=" + SECRET)
                .run(context -> assertThat(perform(context, signedDelivery()).getStatus())
                        .isEqualTo(204));
    }

    @Test
    void leavesTheSignatureAsTheOnlyCheckOnADelivery() {
        // Spring Security lets the unsigned POST through to the controller, which refuses it. A 401
        // or 403 here would mean the exemption is incomplete.
        runner.withUserConfiguration(ReadmeExemption.class)
                .withPropertyValues("mailkube.webhook.secret=" + SECRET)
                .run(context -> assertThat(
                                perform(context, post(PATH).content("{}")).getStatus())
                        .isEqualTo(400));
    }

    @Test
    void refusesBothVerbsUnderTheDefaultChainWithoutTheExemption() {
        // The control. Without it, the tests above would pass just as well on a context where
        // Spring Security never ran.
        runner.withUserConfiguration(DefaultSecurity.class)
                .withPropertyValues("mailkube.webhook.secret=" + SECRET)
                .run(context -> {
                    assertThat(perform(context, handshake()).getStatus()).isNotEqualTo(200);
                    assertThat(perform(context, signedDelivery()).getStatus()).isEqualTo(403);
                });
    }

    @Test
    void documentsTheExemptionThisSuiteApplies() throws IOException {
        // The README's lines are what an application copies. Changing them without this suite
        // would document a fix nothing tests.
        assertThat(Files.readString(Path.of("README.md")))
                .contains("http.csrf(csrf -> csrf.ignoringRequestMatchers(\"/mailkube/webhook\"))")
                .contains(".authorizeHttpRequests(auth -> auth.requestMatchers(\"/mailkube/webhook\").permitAll());");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class DefaultSecurity {}

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    static class ReadmeExemption {
        @Bean
        SecurityFilterChain application(HttpSecurity http) throws Exception {
            // The README's lines, verbatim, then an application that requires a login everywhere else.
            http.csrf(csrf -> csrf.ignoringRequestMatchers("/mailkube/webhook"))
                    .authorizeHttpRequests(
                            auth -> auth.requestMatchers("/mailkube/webhook").permitAll());
            http.authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                    .formLogin(withDefaults())
                    .httpBasic(withDefaults());
            return http.build();
        }
    }
}
