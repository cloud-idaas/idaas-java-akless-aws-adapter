package com.cloud_idaas.adapter.aws.pam;

import com.cloud_idaas.core.cache.StaleValueBehavior;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import com.cloud_idaas.core.config.HttpConfiguration;
import com.cloud_idaas.core.config.IDaaSClientConfig;
import com.cloud_idaas.core.config.IdentityAuthenticationConfiguration;
import com.cloud_idaas.core.config.UserAgentContext;
import com.cloud_idaas.core.config.UserAgentConfig;
import com.cloud_idaas.core.domain.constants.ClientDeployEnvironmentEnum;
import com.cloud_idaas.core.factory.IDaaSCredentialProviderFactory;
import com.cloud_idaas.core.exception.ClientException;
import com.cloud_idaas.core.exception.CredentialException;
import com.cloud_idaas.core.exception.HttpException;
import com.cloud_idaas.core.exception.ServerException;
import com.cloud_idaas.core.http.HttpResponse;
import com.cloud_idaas.core.util.TokenAuthnMethod;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public class PamTransportTest {
    @Test void closeDisposesOnlyOwnedClients() throws Exception {
        HttpConfiguration http = new HttpConfiguration();
        http.setUseHttpsProxy(false);
        IDaaSPamAwsCredentialsProvider provider = IDaaSPamAwsCredentialsProvider.builder(http)
                .roleArn("role").idaasInstanceId("fixture").developerApiEndpoint("example.invalid")
                .oidcTokenProvider(() -> "fixture").build();
        java.lang.reflect.Field field = provider.getClass().getDeclaredField("httpClient");
        field.setAccessible(true);
        Object selected = field.get(provider);
        com.cloud_idaas.core.http.HttpClient owned = (com.cloud_idaas.core.http.HttpClient) selected;
        provider.close();
        assertEquals("HttpClientClosed", assertThrows(com.cloud_idaas.core.exception.ConfigException.class,
                () -> owned.send(null)).getErrorCode());
        class Borrowed implements com.cloud_idaas.core.http.HttpClient, AutoCloseable {
            boolean closed;
            public HttpResponse send(com.cloud_idaas.core.http.HttpRequest request) { return new HttpResponse(200, "{}"); }
            public void close() { closed = true; }
        }
        Borrowed borrowed = new Borrowed();
        http.setHttpClient(borrowed);
        IDaaSPamAwsCredentialsProvider.builder(http)
                .roleArn("role").idaasInstanceId("fixture").developerApiEndpoint("example.invalid")
                .oidcTokenProvider(() -> "fixture").build().close();
        assertFalse(borrowed.closed);
        assertEquals(200, borrowed.send(null).getStatusCode());
    }

    @Test void proxySnapshotRejectsAuthenticationWithoutSendingTargetCredentials() throws Exception {
        for (int status : new int[]{407, 502, 503}) checkProxyFailure(status);
    }

    private void checkProxyFailure(int status) throws Exception {
        try (java.net.ServerSocket proxy = new java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))) {
            proxy.setSoTimeout(4000);
            java.util.concurrent.FutureTask<String> observed = new java.util.concurrent.FutureTask<>(() -> {
                try (java.net.Socket socket = proxy.accept()) {
                    socket.setSoTimeout(4000);
                    java.io.BufferedReader input = new java.io.BufferedReader(new java.io.InputStreamReader(
                            socket.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII));
                    StringBuilder headers = new StringBuilder();
                    for (String line; (line = input.readLine()) != null && !line.isEmpty();) headers.append(line).append('\n');
                    socket.getOutputStream().write(("HTTP/1.1 " + status + " Rejected\r\nRetry-After: 00\r\nContent-Length: 0\r\n\r\n")
                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    return headers.toString();
                }
            });
            new Thread(observed).start();
            HttpConfiguration http = new HttpConfiguration();
            http.setUseHttpsProxy(true);
            http.setHttpsProxy("http://127.0.0.1:" + proxy.getLocalPort());
            http.setReadTimeout(2000);
            IDaaSPamAwsCredentialsProvider provider = IDaaSPamAwsCredentialsProvider.builder(http)
                    .roleArn("role").idaasInstanceId("fixture").developerApiEndpoint("example.invalid")
                    .oidcTokenProvider(() -> "private-fixture").build();
            http.setUseHttpsProxy(false);
            try {
                RuntimeException error = assertThrows(RuntimeException.class, provider::resolveCredentials);
                assertEquals(status != 407, com.cloud_idaas.core.exception.ErrorClassifier.isRetryable(error));
                proxy.setSoTimeout(100);
                assertThrows(java.net.SocketTimeoutException.class, proxy::accept);
            } finally {
                provider.close();
            }
            String head = observed.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(head.startsWith("CONNECT example.invalid:443 "));
            assertFalse(head.contains("private-fixture"));
            assertFalse(head.toLowerCase(java.util.Locale.ROOT).contains("authorization:"));
        }
    }

    private static final String COMPONENT = "idaas-java-akless-aws-adapter/0.1.0-beta";
    private static final String STS_RESPONSE = "{\"cloudAccountRoleAccessCredential\":{\"awsStsToken\":{\"accessKeyId\":\"sample\",\"secretAccessKey\":\"sample\",\"sessionToken\":\"sample\",\"expiration\":\"2099-01-01T00:00:00Z\"}}}";
    private static final String JWT = "eyJhbGciOiJub25lIn0.eyJleHAiOjQxMDI0NDQ4MDB9.";

    private static IDaaSPamAwsCredentialsProvider.Builder durationBuilder(AtomicReference<String> query) {
        HttpConfiguration http = new HttpConfiguration();
        http.setHttpClient(request -> {
            query.set(java.net.URI.create(request.getUrl()).getRawQuery());
            return new HttpResponse(200, STS_RESPONSE);
        });
        return IDaaSPamAwsCredentialsProvider.builder(http).roleArn("role").idaasInstanceId("fixture")
                .developerApiEndpoint("example.invalid").oidcTokenProvider(() -> "fixture");
    }

    @Test
    void durationIsOnlySentWhenConfigured() {
        AtomicReference<String> query = new AtomicReference<>();
        IDaaSPamAwsCredentialsProvider.Builder builder = durationBuilder(query);
        builder.build().refreshCredential();
        assertEquals("cloudAccountRoleExternalId=role", query.get());
        for (int seconds : new int[]{900, 3600, 43200}) {
            builder.durationSeconds(seconds).build().refreshCredential();
            assertTrue(java.util.Arrays.asList(query.get().split("&")).contains("durationSeconds=" + seconds));
        }
        builder.durationSeconds(null).build().refreshCredential();
        assertEquals("cloudAccountRoleExternalId=role", query.get());
    }

    @Test
    void factorySendsDurationOnlyForExplicitRequests(@TempDir Path directory) throws Exception {
        Path assertion = Files.write(directory.resolve("token"), JWT.getBytes(StandardCharsets.UTF_8));
        List<String> pamQueries = new ArrayList<>();
        HttpConfiguration http = new HttpConfiguration();
        http.setHttpClient(request -> {
            if (request.getUrl().endsWith("/token")) {
                return new HttpResponse(200, "{\"access_token\":\"fixture\",\"token_type\":\"Bearer\",\"expires_in\":3600}");
            }
            pamQueries.add(java.net.URI.create(request.getUrl()).getRawQuery());
            return new HttpResponse(200, STS_RESPONSE);
        });
        IDaaSCredentialProviderFactory.reset();
        try {
            IDaaSCredentialProviderFactory.configure(config(assertion, http));
            IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("role").resolveCredentials();
            IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("role", 1800).resolveCredentials();
            IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("role", null).resolveCredentials();
            assertThrows(IllegalArgumentException.class,
                    () -> IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("role", 899));
            assertThrows(IllegalArgumentException.class,
                    () -> IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("role", 43201));

            assertEquals(3, pamQueries.size());
            assertEquals("cloudAccountRoleExternalId=role", pamQueries.get(0));
            assertTrue(java.util.Arrays.asList(pamQueries.get(1).split("&")).contains("durationSeconds=1800"));
            assertEquals("cloudAccountRoleExternalId=role", pamQueries.get(2));
        } finally {
            IDaaSCredentialProviderFactory.reset();
        }
    }

    @Test
    void prefetchRunsOffCallerAndStaleRefreshRunsOnCaller() throws Exception {
        verifyRefreshThreads(true);
    }

    @Test
    void explicitBlockingPrefetchRunsOnCaller() throws Exception {
        verifyRefreshThreads(false);
    }

    @Test
    void coldStartRetriesThrottlingButRenewalKeepsCommittedDiagnostics() {
        Instant start = Instant.parse("2098-12-31T12:00:00Z");
        AtomicReference<Instant> now = new AtomicReference<>(start);
        Clock clock = new Clock() {
            public Instant instant() { return now.get(); }
            public ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
        };
        AtomicInteger calls = new AtomicInteger();
        HttpConfiguration http = new HttpConfiguration();
        http.setHttpClient(request -> {
            int attempt = calls.incrementAndGet();
            if (attempt == 2) return new HttpResponse(200, STS_RESPONSE);
            if (attempt == 4) return new HttpResponse(200,
                    STS_RESPONSE.replace("2099-01-01T00:00:00Z", "2098-12-31T23:59:59Z"));
            return new HttpResponse(400, "{\"Code\":\"Throttling.User\"}");
        });
        IDaaSPamAwsCredentialsProvider provider = IDaaSPamAwsCredentialsProvider.builder(http, clock)
                .roleArn("role").idaasInstanceId("instance").developerApiEndpoint("example.invalid")
                .asyncCredentialUpdateEnabled(false).oidcTokenProvider(() -> "token-" + calls.get()).build();
        Object first = provider.resolveCredentials();
        assertEquals(2, calls.get());
        assertEquals("token-1", provider.getOIDCToken());
        now.set(start.plusSeconds(36000));
        assertSame(first, provider.resolveCredentials());
        assertSame(first, provider.resolveCredentials());
        assertEquals(3, calls.get());
        assertEquals("token-1", provider.getOIDCToken());
        now.set(now.get().plusSeconds(2));
        assertSame(first, provider.resolveCredentials());
        assertEquals(4, calls.get());
        assertEquals("token-1", provider.getOIDCToken());
    }

    private void verifyRefreshThreads(boolean useDefaultStrategy) throws Exception {
        Instant start = Instant.parse("2098-12-31T12:00:00Z");
        AtomicReference<Instant> now = new AtomicReference<>(start);
        java.util.concurrent.CountDownLatch prefetched = new java.util.concurrent.CountDownLatch(1);
        AtomicReference<Thread> refreshThread = new AtomicReference<>();
        Clock clock = new Clock() {
            public Instant instant() {
                // Let the failed prefetch sample its cooldown start before advancing to stale.
                Instant sampled = now.get();
                if (Thread.currentThread() == refreshThread.get()) prefetched.countDown();
                return sampled;
            }
            public ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
        };
        AtomicInteger attempts = new AtomicInteger();
        HttpConfiguration http = new HttpConfiguration();
        http.setHttpClient(request -> {
            if (attempts.incrementAndGet() == 1) return new HttpResponse(200, STS_RESPONSE);
            refreshThread.set(Thread.currentThread());
            return new HttpResponse(503, "");
        });
        IDaaSPamAwsCredentialsProvider.Builder builder = IDaaSPamAwsCredentialsProvider.builder(http, clock)
                .durationSeconds(900).roleArn("role").idaasInstanceId("instance")
                .developerApiEndpoint("example.invalid").oidcTokenProvider(() -> "fixture");
        if (!useDefaultStrategy) builder.asyncCredentialUpdateEnabled(false);
        IDaaSPamAwsCredentialsProvider provider = builder.build();
        Object original = provider.resolveCredentials();
        now.set(start.plusSeconds(8 * 3600 - 1));
        assertSame(original, provider.resolveCredentials());
        assertEquals(1, attempts.get());
        // The PAM response has 12 hours left. Allow the cache's bounded jitter past the 2/3 point.
        now.set(start.plusSeconds(8 * 3600));
        assertSame(original, provider.resolveCredentials());
        assertTrue(prefetched.await(5, java.util.concurrent.TimeUnit.SECONDS));
        if (useDefaultStrategy) {
            assertNotSame(Thread.currentThread(), refreshThread.get());
        } else {
            assertSame(Thread.currentThread(), refreshThread.get());
        }
        // At 4/5, a failed synchronous refresh may still reuse the unexpired STS.
        now.set(start.plusSeconds(12 * 3600 * 4 / 5));
        assertSame(original, provider.resolveCredentials());
        assertSame(Thread.currentThread(), refreshThread.get());
        assertEquals(3, attempts.get());
    }

    @Test
    void rejectsDurationsOutsideTheEiamRange() {
        IDaaSPamAwsCredentialsProvider.Builder builder = durationBuilder(new AtomicReference<>());
        assertThrows(IllegalArgumentException.class, () -> builder.durationSeconds(899).build());
        assertThrows(IllegalArgumentException.class, () -> builder.durationSeconds(43201).build());
    }

    @Test
    void missingOrUnfilteredVersionFallsBackWithoutBlockingAuthentication() {
        String expected = "idaas-java-akless-aws-adapter/unknown";
        assertEquals(expected, UserAgentConfig.component(IDaaSPamAwsCredentialsProvider.class, "absent.properties",
                "idaas-java-akless-aws-adapter"));
        assertEquals(expected, UserAgentConfig.component(IDaaSPamAwsCredentialsProvider.class, "fixtures/version.properties",
                "idaas-java-akless-aws-adapter"));
    }

    @Test
    void standaloneBuilderSendsOneUserAgentAndBearerHeaderOverHttp() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<Headers> captured = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            captured.set(exchange.getRequestHeaders());
            byte[] body = STS_RESPONSE.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (java.io.OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            HttpConfiguration http = new HttpConfiguration();
            http.setUserAgentHostnameEnabled(false);
            http.setUserAgentApplicationName("wire");
            AtomicReference<List<String>> upstream = new AtomicReference<>();
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            IDaaSPamAwsCredentialsProvider provider = IDaaSPamAwsCredentialsProvider.builder(http)
                    .developerApiEndpoint("  " + endpoint + "/// ")
                    .idaasInstanceId("fixture").roleArn("role")
                    .oidcTokenProvider(() -> {
                        upstream.set(UserAgentContext.currentComponents());
                        return "test-assertion";
                    })
                    .build();
            http.setUserAgentApplicationName("changed");
            assertNotNull(UserAgentContext.withComponents(Collections.singletonList("test-wrapper/1"), provider::resolveCredentials));
            assertEquals(endpoint, provider.getDeveloperApiEndpoint());
            assertEquals("/v2/fixture/cloudAccountRoles/_/actions/obtainAccessCredential", path.get());
            assertEquals(Collections.singletonList("Bearer test-assertion"), captured.get().get("Authorization"));
            List<String> ua = captured.get().get("User-Agent");
            assertEquals(1, ua.size());
            assertTrue(ua.get(0).startsWith(COMPONENT + " idaas-java-core-sdk/0.1.0-beta Java/"), ua.get(0));
            assertTrue(ua.get(0).contains(" OS("), ua.get(0));
            assertFalse(ua.get(0).contains("test-wrapper/1"), ua.get(0));
            assertTrue(ua.get(0).contains("app/wire"));
            assertFalse(ua.get(0).contains("hostname/"));
            assertEquals(1, java.util.Arrays.stream(ua.get(0).split(" ")).filter(COMPONENT::equals).count());
            assertEquals(Collections.singletonList("test-wrapper/1"), upstream.get());
            assertFalse(upstream.get().contains(COMPONENT));
            assertTrue(UserAgentContext.currentComponents().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void factoryKeepsTransportAndIdentityAcrossResetDuringWarmup(@TempDir Path directory) throws Exception {
        Path assertion = Files.write(directory.resolve("token"), JWT.getBytes(StandardCharsets.UTF_8));
        List<String> userAgents = new ArrayList<>();
        AtomicInteger pamCalls = new AtomicInteger();
        HttpConfiguration http = new HttpConfiguration();
        http.setConnectTimeout(4321);
        http.setReadTimeout(6789);
        http.setUserAgentHostnameEnabled(false);
        http.setUserAgentDeploymentEnvironment("test");
        http.setHttpClient(request -> {
            List<String> values = request.getHeaders().get("User-Agent");
            assertEquals(1, values.size());
            userAgents.add(values.get(0));
            if (request.getUrl().endsWith("/token")) {
                IDaaSClientConfig next = config(assertion, new HttpConfiguration());
                next.setDeveloperApiEndpoint("https://replacement.invalid");
                next.setIdaasInstanceId("replacement");
                IDaaSCredentialProviderFactory.reset();
                IDaaSCredentialProviderFactory.configure(next);
                return new HttpResponse(200, "{\"access_token\":\"fixture\",\"token_type\":\"Bearer\",\"expires_in\":3600}");
            }
            assertTrue(request.getUrl().startsWith("https://pam.example.invalid/v2/instance/"), request.getUrl());
            pamCalls.incrementAndGet();
            return new HttpResponse(200, STS_RESPONSE);
        });
        IDaaSClientConfig cfg = config(assertion, http);
        cfg.setStaleValueBehavior(StaleValueBehavior.STRICT);
        IDaaSCredentialProviderFactory.reset();
        try {
            IDaaSCredentialProviderFactory.configure(cfg);
            IDaaSPamAwsCredentialsProvider provider = IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("role");
            java.lang.reflect.Field policy = provider.getCachedResultSupplier().getClass().getDeclaredField("staleValueBehavior");
            policy.setAccessible(true);
            assertEquals(StaleValueBehavior.STRICT, policy.get(provider.getCachedResultSupplier()));
            assertEquals(4321, provider.getConnectTimeout());
            assertEquals(6789, provider.getReadTimeout());
            assertNotNull(provider.resolveCredentials());
            assertNotNull(provider.resolveCredentials());
            assertEquals(1, pamCalls.get());
            assertEquals(2, userAgents.size());
            assertTrue(userAgents.get(0).startsWith("idaas-java-core-sdk/"), userAgents.get(0));
            assertFalse(userAgents.get(0).contains(COMPONENT), userAgents.get(0));
            assertTrue(userAgents.get(1).startsWith(COMPONENT + " idaas-java-core-sdk/"), userAgents.get(1));
            for (String ua : userAgents) {
                assertTrue(ua.contains("deployment/test"), ua);
                assertFalse(ua.contains("hostname/"), ua);
            }
        } finally {
            IDaaSCredentialProviderFactory.reset();
        }
    }

    private static IDaaSClientConfig config(Path assertion, HttpConfiguration http) {
        IDaaSClientConfig cfg = new IDaaSClientConfig();
        cfg.setClientId("client");
        cfg.setIdaasInstanceId("instance");
        cfg.setIssuer("https://example.invalid");
        cfg.setTokenEndpoint("https://example.invalid/token");
        cfg.setDeveloperApiEndpoint("https://pam.example.invalid");
        cfg.setScope("demo|read");
        cfg.setHttpConfiguration(http);
        IdentityAuthenticationConfiguration auth = new IdentityAuthenticationConfiguration();
        auth.setAuthnMethod(TokenAuthnMethod.OIDC);
        auth.setClientDeployEnvironment(ClientDeployEnvironmentEnum.KUBERNETES);
        auth.setApplicationFederatedCredentialName("test");
        auth.setOidcTokenFilePath(assertion.toString());
        cfg.setAuthnConfiguration(auth);
        return cfg;
    }

    @Test
    void factoryAcceptsConfigurationWithoutHttpSection(@TempDir Path directory) throws Exception {
        Path assertion = Files.write(directory.resolve("token"), JWT.getBytes(StandardCharsets.UTF_8));
        IDaaSClientConfig cfg = config(assertion, null);
        cfg.getAuthnConfiguration().setAuthnMethod(TokenAuthnMethod.PLUGIN);
        cfg.getAuthnConfiguration().setPluginName("fixture-plugin");
        try {
            IDaaSCredentialProviderFactory.reset();
            IDaaSCredentialProviderFactory.configure(cfg);
            IDaaSPamAwsCredentialsProvider provider = IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("role");
            assertEquals(new HttpConfiguration().getConnectTimeout(), provider.getConnectTimeout());
            assertEquals(new HttpConfiguration().getReadTimeout(), provider.getReadTimeout());
        } finally {
            IDaaSCredentialProviderFactory.reset();
        }
    }

    public static final class FixturePlugin implements com.cloud_idaas.core.provider.PluginCredentialProvider {
        @Override public String getName() { return "fixture-plugin"; }

        @Override public com.cloud_idaas.core.credential.IDaaSTokenResponse getIDaaSCredential(String scope) {
            com.cloud_idaas.core.credential.IDaaSTokenResponse token = new com.cloud_idaas.core.credential.IDaaSTokenResponse();
            token.setAccessToken("fixture-token");
            token.setExpiresIn(3600);
            return token;
        }
    }

    @Test
    void commonPamExpirationLimitsTheCacheEvenWhenVendorCredentialsRemainValid() {
        Instant now = Instant.parse("2030-01-01T00:00:00Z");
        AtomicReference<Instant> current = new AtomicReference<>(now);
        Clock clock = new Clock() {
            public Instant instant() { return current.get(); }
            public ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
        };
        String envelope = "\"cloudAccountRoleAccessCredential\":{";
        String bounded = STS_RESPONSE.replace(envelope, envelope + "\"accessCredentialExpiresAt\":" + now.plusSeconds(30).getEpochSecond() + ",");
        AtomicInteger attempts = new AtomicInteger();
        HttpConfiguration http = new HttpConfiguration();
        http.setHttpClient(request -> attempts.incrementAndGet() == 1
                ? new HttpResponse(200, bounded) : new HttpResponse(503, ""));
        IDaaSPamAwsCredentialsProvider provider = IDaaSPamAwsCredentialsProvider.builder(http, clock)
                .developerApiEndpoint("example.invalid").roleArn("role").idaasInstanceId("instance")
                .oidcTokenProvider(() -> "fixture").build();
        assertNotNull(provider.resolveCredentials());
        current.set(now.plusSeconds(30));
        assertThrows(com.cloud_idaas.core.exception.CacheException.class, provider::resolveCredentials);
        assertEquals(2, attempts.get());
    }

    @Test
    void malformedCredentialsAndExpiredResponsesAreRejectedBeforePublication() {
        String key = "\"accessKeyId\":\"sample\"";
        for (String body : java.util.Arrays.asList(null, "private-marker", "[]",
                "{\"cloudAccountRoleAccessCredential\":[]}", STS_RESPONSE.replace(key, "\"accessKeyId\":{}"),
                STS_RESPONSE.replace(key, "\"accessKeyId\":false"), STS_RESPONSE.replace(key, "\"accessKeyId\":null"),
                STS_RESPONSE.replace(key, "\"accessKeyId\":\" \""), STS_RESPONSE.replace(key, "\"other\":\"private-marker\""),
                STS_RESPONSE.replace("2099-01-01T00:00:00Z", "private-marker"))) {
            CredentialException invalid = assertThrows(CredentialException.class,
                    () -> refreshWith(request -> new HttpResponse(200, body)));
            assertNull(invalid.getCause());
            assertFalse(invalid.getMessage().contains("private-marker"));
        }
        for (String timestamp : new String[]{"1970-01-01T00:00:00Z", "2000-01-01T00:00:00Z"}) {
            String expired = STS_RESPONSE.replace("2099-01-01T00:00:00Z", timestamp);
            CredentialException error = assertThrows(CredentialException.class,
                    () -> refreshWith(request -> new HttpResponse(200, expired)));
            assertEquals("ExpiredPamCredential", error.getErrorCode());
        }
    }

    @Test
    void defaultLenientAndExplicitStrictBothStopAtHardExpiry() {
        for (boolean strict : new boolean[]{false, true}) {
            Instant start = Instant.parse("2098-12-31T23:58:20Z");
            AtomicReference<Instant> now = new AtomicReference<>(start);
            Clock clock = new Clock() {
                public Instant instant() { return now.get(); }
                public ZoneId getZone() { return java.time.ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return this; }
            };
            HttpConfiguration http = new HttpConfiguration();
            AtomicInteger attempts = new AtomicInteger();
            http.setHttpClient(request -> attempts.incrementAndGet() == 1
                    ? new HttpResponse(200, STS_RESPONSE) : new HttpResponse(503, ""));
            IDaaSPamAwsCredentialsProvider.Builder builder = IDaaSPamAwsCredentialsProvider.builder(http, clock).roleArn("role")
                    .idaasInstanceId("instance").developerApiEndpoint("example.invalid").oidcTokenProvider(() -> "fixture");
            if (strict) builder.staleValueBehavior(StaleValueBehavior.STRICT);
            IDaaSPamAwsCredentialsProvider provider = builder.build();
            Object original = provider.resolveCredentials();
            now.set(start.plusSeconds(99));
            if (strict) assertThrows(com.cloud_idaas.core.exception.CacheException.class, provider::resolveCredentials);
            else assertSame(original, provider.resolveCredentials());
            now.set(start.plusSeconds(100));
            assertThrows(com.cloud_idaas.core.exception.CacheException.class, provider::resolveCredentials);
            assertEquals(3, attempts.get());
            now.set(start.plusSeconds(100).plusMillis(100));
            assertThrows(com.cloud_idaas.core.exception.CacheException.class, provider::resolveCredentials);
            assertEquals(3, attempts.get());
            now.set(start.plusSeconds(102));
            assertThrows(com.cloud_idaas.core.exception.CacheException.class, provider::resolveCredentials);
            assertEquals(4, attempts.get());
        }
    }

    @Test
    void injectedTransportKeepsUserAgentAndRejectsBuilderTimeoutOverrides() {
        HttpConfiguration http = new HttpConfiguration();
        http.setUserAgentOverride("standalone/1");
        AtomicReference<List<String>> received = new AtomicReference<>();
        http.setHttpClient(request -> {
            received.set(request.getHeaders().get("User-Agent"));
            return new HttpResponse(200, STS_RESPONSE);
        });
        IDaaSPamAwsCredentialsProvider.Builder builder = IDaaSPamAwsCredentialsProvider.builder(http)
                .roleArn("role").idaasInstanceId("fixture").developerApiEndpoint("example.invalid")
                .oidcTokenProvider(() -> "fixture");
        IDaaSPamAwsCredentialsProvider provider = builder.build();
        assertThrows(UnsupportedOperationException.class, () -> builder.connectionTimeout(900).build());
        assertThrows(UnsupportedOperationException.class, () -> builder.connectionTimeout(null).readTimeout(65000).build());
        assertNotNull(provider.resolveCredentials());
        assertEquals(Collections.singletonList("standalone/1"), received.get());
    }

    @Test
    void subsecondCredentialRetainsDistinctRefreshWindows() {
        Instant now = Instant.parse("2030-01-01T00:00:00.100Z");
        Instant expiry = now.plusMillis(800);
        HttpConfiguration http = new HttpConfiguration();
        http.setHttpClient(request -> new HttpResponse(200, STS_RESPONSE.replace("2099-01-01T00:00:00Z", expiry.toString())));
        IDaaSPamAwsCredentialsProvider provider = IDaaSPamAwsCredentialsProvider
                .builder(http, Clock.fixed(now, java.time.ZoneOffset.UTC)).roleArn("role")
                .idaasInstanceId("fixture").developerApiEndpoint("example.invalid").oidcTokenProvider(() -> "fixture").build();
        com.cloud_idaas.core.cache.RefreshResult<?> result = provider.refreshCredential();
        assertTrue(result.getPrefetchTime().isAfter(now));
        assertTrue(result.getStaleTime().isAfter(result.getPrefetchTime()));
        assertTrue(expiry.isAfter(result.getStaleTime()));
        assertSame(provider.resolveCredentials(), provider.resolveCredentials());
    }

    @Test
    void adapterOwnedClientAppliesReadTimeout() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch received = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/", exchange -> {
            received.countDown();
            try {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                exchange.sendResponseHeaders(200, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            IDaaSPamAwsCredentialsProvider provider = IDaaSPamAwsCredentialsProvider.builder()
                    .connectionTimeout(2000).readTimeout(150).roleArn("role").idaasInstanceId("fixture")
                    .developerApiEndpoint("http://127.0.0.1:" + server.getAddress().getPort())
                    .oidcTokenProvider(() -> "fixture").build();
            ServerException failure = assertThrows(ServerException.class, provider::refreshCredential);
            assertEquals("Read Timeout", failure.getErrorCode());
            assertEquals(0L, received.getCount());
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void cachedProviderRejectsAlreadyExpiredStsResult() {
        HttpConfiguration http = new HttpConfiguration();
        http.setHttpClient(request -> new HttpResponse(200, STS_RESPONSE.replace("2099-", "2000-")));
        IDaaSPamAwsCredentialsProvider provider = IDaaSPamAwsCredentialsProvider.builder(http)
                .roleArn("role").idaasInstanceId("fixture").developerApiEndpoint("example.invalid")
                .oidcTokenProvider(() -> "fixture").build();
        assertThrows(com.cloud_idaas.core.exception.CacheException.class, provider::resolveCredentials);
    }

    @Test
    void explicitClientRejectsNonSuccessAndSanitizesFailures() {
        ClientException denied = assertThrows(ClientException.class, () ->
                refreshWith(request -> new HttpResponse(403, STS_RESPONSE)));
        assertEquals(403, denied.getStatusCode());
        HttpResponse throttled = new HttpResponse(400, "{\"error_code\":\"Throttling.Api\",\"message\":\"private-marker\"}");
        throttled.setHeaders(java.util.Collections.singletonMap("x-IDaaS-Request-ID", "reqpre_cloud"));
        ClientException gateway = assertThrows(ClientException.class, () ->
                refreshWith(request -> throttled));
        assertEquals("Throttling.Api", gateway.getErrorCode());
        assertEquals("reqpre_cloud", gateway.getRequestId());
        assertFalse(gateway.getMessage().contains("private-marker"));

        HttpException failure = assertThrows(HttpException.class, () ->
                refreshWith(request -> { throw new IllegalStateException("private-marker"); }));
        assertFalse(failure.getMessage().contains("private-marker"));
        assertNull(failure.getCause());
        assertThrows(HttpException.class, () -> refreshWith(request -> null));
    }

    private static void refreshWith(com.cloud_idaas.core.http.HttpClient client) {
        HttpConfiguration http = new HttpConfiguration();
        http.setHttpClient(client);
        IDaaSPamAwsCredentialsProvider.builder(http).developerApiEndpoint("example.invalid")
                .roleArn("role").idaasInstanceId("fixture").oidcTokenProvider(() -> "fixture")
                .build().refreshCredential();
    }

    @Test
    void normalizesBareHostsAndRejectsEmptyEndpoints() {
        IDaaSPamAwsCredentialsProvider.Builder builder = IDaaSPamAwsCredentialsProvider.builder()
                .roleArn("role").idaasInstanceId("fixture").oidcTokenProvider(() -> "test");
        assertEquals("https://example.invalid", builder.developerApiEndpoint(" example.invalid/// ").build().getDeveloperApiEndpoint());
        assertEquals("https://example.invalid", builder.developerApiEndpoint("https://example.invalid/").build().getDeveloperApiEndpoint());
        assertEquals("http://localhost:8080/base", builder.developerApiEndpoint("http://localhost:8080/base/").build().getDeveloperApiEndpoint());
        IllegalArgumentException invalidUri = assertThrows(IllegalArgumentException.class, () ->
                builder.developerApiEndpoint("https://example.invalid/ private-marker").build());
        assertFalse(invalidUri.getMessage().contains("private-marker"));
        assertNull(invalidUri.getCause());
        for (String endpoint : new String[]{"   ", "/", "///", "//example.invalid", "https://", "ftp://example.invalid",
                "https://user@example.invalid", "example.invalid/base?scope=1", "example.invalid/base#anchor"}) {
            assertThrows(IllegalArgumentException.class, () -> builder.developerApiEndpoint(endpoint).build(), endpoint);
        }
    }
}
