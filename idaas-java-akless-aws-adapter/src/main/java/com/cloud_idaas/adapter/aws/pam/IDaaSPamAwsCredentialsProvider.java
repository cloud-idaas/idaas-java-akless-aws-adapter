package com.cloud_idaas.adapter.aws.pam;

import com.cloud_idaas.adapter.aws.domain.constants.CredentialConstants;
import com.cloud_idaas.adapter.aws.domain.constants.RequestConstants;
import com.cloud_idaas.core.cache.RefreshResult;
import com.cloud_idaas.core.cache.StaleValueBehavior;
import com.cloud_idaas.core.config.HttpConfiguration;
import com.cloud_idaas.core.config.UserAgentConfig;
import com.cloud_idaas.core.domain.constants.HttpConstants;
import com.cloud_idaas.core.exception.CredentialException;
import com.cloud_idaas.core.http.HttpClient;
import com.cloud_idaas.core.http.HttpClientFactory;
import com.cloud_idaas.core.http.HttpMethod;
import com.cloud_idaas.core.http.HttpRequest;
import com.cloud_idaas.core.http.HttpResponse;
import com.cloud_idaas.core.implementation.AbstractRefreshedCredentialProvider;
import com.cloud_idaas.core.provider.OidcTokenProvider;
import com.cloud_idaas.core.util.RequestUtil;
import com.cloud_idaas.core.util.CredentialJsonFields;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.Clock;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * IDaaS PAM AWS credentials provider.
 *
 * <p>Requests AWS STS temporary credentials from the PAM Developer API using an
 * OIDC Token, with automatic caching and expiration-based refresh backed by
 * {@link AbstractRefreshedCredentialProvider}. Implements {@link AwsCredentialsProvider}
 * so it can be used directly with all AWS service clients. Reuse a provider for
 * the lifetime of the same role and IDaaS identity to share its transport and cached credentials.
 */
public class IDaaSPamAwsCredentialsProvider
        extends AbstractRefreshedCredentialProvider<AwsSessionCredentials>
        implements AwsCredentialsProvider, AutoCloseable {

    /** Release the adapter's managed HTTP pool, leaving injected clients untouched. */
    @Override public void close() {
        HttpClientFactory.closeOwnedClient(httpClient);
    }
    private static final java.util.logging.Logger LOGGER =
            java.util.logging.Logger.getLogger(IDaaSPamAwsCredentialsProvider.class.getName());
    static final String COMPONENT = UserAgentConfig.component(
            IDaaSPamAwsCredentialsProvider.class, "version.properties", "idaas-java-akless-aws-adapter");
    static final List<String> COMPONENTS = Collections.singletonList(COMPONENT);

    private static final int MIN_DURATION_SECONDS = 900;
    private static final int MAX_DURATION_SECONDS = 43200;

    private final String roleArn;
    private final Integer durationSeconds;

    // Volatile: updated during refresh which may be triggered from different threads.
    private volatile String oidcToken;
    private final OidcTokenProvider oidcTokenProvider;

    private final HttpConfiguration httpConfiguration;
    private final HttpClient httpClient;

    private final String idaasInstanceId;
    private String developerApiEndpoint;
    private String developerApiPath;

    private IDaaSPamAwsCredentialsProvider(BuilderImpl builder) {
        super(builder);

        if (builder.developerApiEndpoint == null || builder.developerApiEndpoint.trim().isEmpty()) {
            throw new IllegalArgumentException("developerApiEndpoint cannot be empty.");
        }
        if (builder.idaasInstanceId == null || builder.idaasInstanceId.isEmpty()) {
            throw new IllegalArgumentException("idaasInstanceId cannot be empty.");
        }
        if (builder.oidcTokenProvider == null) {
            throw new IllegalArgumentException("oidcTokenProvider cannot be null.");
        }
        if (builder.roleArn == null || builder.roleArn.isEmpty()) {
            throw new IllegalArgumentException("roleArn cannot be empty.");
        }

        String endpoint = builder.developerApiEndpoint.trim();
        String absoluteEndpoint = endpoint.contains("://") ? endpoint : "https://" + endpoint;
        URI uri;
        try {
            uri = new URI(absoluteEndpoint);
        } catch (java.net.URISyntaxException invalid) {
            throw new IllegalArgumentException("Invalid developerApiEndpoint.");
        }
        if (uri.getHost() == null || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("developerApiEndpoint must specify an HTTP(S) host.");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("developerApiEndpoint must not contain user info, a query or a fragment.");
        }
        if ("http".equalsIgnoreCase(uri.getScheme())) {
            LOGGER.warning("The configured PAM endpoint uses HTTP. Use HTTPS to protect credentials in transit.");
        }
        this.developerApiEndpoint = absoluteEndpoint.replaceAll("/+$", "");
        this.roleArn = builder.roleArn;
        this.durationSeconds = builder.durationSeconds;
        if (durationSeconds != null && (durationSeconds < MIN_DURATION_SECONDS || durationSeconds > MAX_DURATION_SECONDS)) {
            throw new IllegalArgumentException(String.format("durationSeconds must be between %d and %d inclusive.",
                    MIN_DURATION_SECONDS, MAX_DURATION_SECONDS));
        }
        this.oidcTokenProvider = builder.oidcTokenProvider;
        this.httpConfiguration = HttpConfiguration.copy(builder.httpConfiguration);
        if (httpConfiguration.getHttpClient() != null && (builder.connectionTimeout != null || builder.readTimeout != null)) {
            throw new UnsupportedOperationException("Configure timeouts directly on the injected HTTP client.");
        }
        if (builder.connectionTimeout != null) {
            this.httpConfiguration.setConnectTimeout(builder.connectionTimeout);
        }
        if (builder.readTimeout != null) {
            this.httpConfiguration.setReadTimeout(builder.readTimeout);
        }
        this.httpClient = HttpClientFactory.createClient(this.httpConfiguration);
        this.idaasInstanceId = builder.idaasInstanceId;

        this.developerApiPath = String.format(RequestConstants.OBTAIN_ACCESS_CREDENTIAL_PATH, this.idaasInstanceId);
    }

    /**
     * Creates a new builder for {@link IDaaSPamAwsCredentialsProvider}.
     *
     * @return a new builder instance
     */
    public static Builder builder() {
        return builder(new HttpConfiguration());
    }

    /** Creates an independent PAM transport using a snapshot of the supplied settings. */
    public static Builder builder(HttpConfiguration configuration) {
        return builder(configuration, Clock.systemUTC());
    }

    static Builder builder(HttpConfiguration configuration, Clock clock) {
        return new BuilderImpl(configuration, clock);
    }

    /**
     * Resolves AWS session credentials.
     *
     * <p>Returns cached credentials if they have not expired; otherwise
     * triggers an automatic refresh from the PAM Developer API.
     *
     * @return AWS session credentials containing accessKeyId, secretAccessKey,
     *         sessionToken, and expirationTime
     */
    @Override
    public AwsCredentials resolveCredentials() {
        return this.getCachedResultSupplier().get();
    }

    @Override
    public RefreshResult<AwsSessionCredentials> refreshCredential() {
        String token = oidcTokenProvider.getOidcToken();
        RefreshResult<AwsSessionCredentials> result = requestSessionCredentials(token);
        oidcToken = token;
        return result;
    }

    @Override
    protected RefreshResult<AwsSessionCredentials> refreshForCache() {
        String token = oidcTokenProvider.getOidcToken();
        return requestSessionCredentials(token).withCommitAction(() -> oidcToken = token);
    }

    private RefreshResult<AwsSessionCredentials> requestSessionCredentials(String token) {
        Map<String, String> queries = new HashMap<>();
        queries.put(RequestConstants.CLOUD_ACCOUNT_ROLE_EXTERNAL_ID, this.roleArn);
        if (durationSeconds != null) {
            queries.put(RequestConstants.DURATION_SECONDS, durationSeconds.toString());
        }
        String url = RequestUtil.composeUrl(this.developerApiEndpoint, this.developerApiPath, queries);
        Map<String, List<String>> headers = new HashMap<>();
        headers.put(HttpConstants.USER_AGENT, Collections.singletonList(
                UserAgentConfig.compose(httpConfiguration, COMPONENT)));
        headers.put(HttpConstants.AUTHORIZATION_HEADER, Collections.singletonList(HttpConstants.BEARER + HttpConstants.SPACE + token));
        HttpRequest httpRequest = new HttpRequest.Builder()
                .httpMethod(HttpMethod.GET)
                .url(url)
                .headers(headers)
                .build();
        HttpResponse httpResponse = httpClient.send(httpRequest);
        CredentialJsonFields.PamStsCredential stsResult = CredentialJsonFields.readPamSts(httpResponse.getBody(),
                CredentialConstants.AWS_STS_TOKEN,
                CredentialConstants.AWS_ACCESS_KEY_ID, CredentialConstants.AWS_SECRET_ACCESS_KEY,
                CredentialConstants.AWS_SESSION_TOKEN);
        long expirationMillis = stsResult.getExpirationMillis();
        long now = clock.millis();
        if (expirationMillis <= now) {
            throw new CredentialException("ExpiredPamCredential", "PAM returned an expired credential.");
        }
        Instant expiry = Instant.ofEpochMilli(expirationMillis);
        Duration remaining = Duration.between(Instant.ofEpochMilli(now), expiry);

        AwsSessionCredentials credential = AwsSessionCredentials.builder()
                .accessKeyId(stsResult.get(CredentialConstants.AWS_ACCESS_KEY_ID))
                .secretAccessKey(stsResult.get(CredentialConstants.AWS_SECRET_ACCESS_KEY))
                .sessionToken(stsResult.get(CredentialConstants.AWS_SESSION_TOKEN))
                .expirationTime(expiry)
                .build();

        // staleTime: 4/5 of lifetime, prefetchTime: 2/3 of lifetime
        Instant staleTime = expiry.minus(remaining.dividedBy(5));
        Instant prefetchTime = expiry.minus(remaining.dividedBy(3));

        return RefreshResult.builder(credential)
                .expiresAt(expiry)
                .preserveRefreshTimes()
                .staleTime(staleTime)
                .prefetchTime(prefetchTime)
                .build();
    }

    public String getIdaasInstanceId() {
        return idaasInstanceId;
    }

    public String getRoleArn() {
        return roleArn;
    }

    public String getOIDCToken() {
        return oidcToken;
    }

    public OidcTokenProvider getOidcTokenProvider() {
        return oidcTokenProvider;
    }

    /** Returns the configuration snapshot's timeout; injected clients manage their own socket settings. */
    public int getConnectTimeout() {
        return httpConfiguration.getConnectTimeout();
    }

    /** Returns the configuration snapshot's timeout; injected clients manage their own socket settings. */
    public int getReadTimeout() {
        return httpConfiguration.getReadTimeout();
    }

    public String getDeveloperApiEndpoint() {
        return developerApiEndpoint;
    }

    public String getDeveloperApiPath() {
        return developerApiPath;
    }

    /**
     * Builder for {@link IDaaSPamAwsCredentialsProvider}.
     */
    public interface Builder
            extends AbstractRefreshedCredentialProvider.Builder<IDaaSPamAwsCredentialsProvider, Builder> {

        Builder developerApiEndpoint(String developerApiEndpoint);

        Builder idaasInstanceId(String idaasInstanceId);

        Builder oidcTokenProvider(OidcTokenProvider oidcTokenProvider);

        /**
         * Sets the SDK builder's refresh failure policy. Older third-party builders may
         * throw UnsupportedOperationException when this optional method is called.
         */
        default Builder staleValueBehavior(StaleValueBehavior policy) {
            throw new UnsupportedOperationException("This builder does not support configuring the refresh policy");
        }

        Builder roleArn(String roleArn);

        /** Requests 900 to 43200 seconds, subject to the cloud role's limit. Null uses the server default. */
        default Builder durationSeconds(Integer durationSeconds) {
            throw new UnsupportedOperationException("This builder does not support configuring durationSeconds");
        }

        Builder connectionTimeout(Integer connectionTimeout);

        Builder readTimeout(Integer readTimeout);

        @Override
        IDaaSPamAwsCredentialsProvider build();
    }

    private static final class BuilderImpl
            extends AbstractRefreshedCredentialProvider.BuilderImpl<IDaaSPamAwsCredentialsProvider, Builder>
            implements Builder {

        private String developerApiEndpoint;
        private String idaasInstanceId;
        private OidcTokenProvider oidcTokenProvider;
        private final HttpConfiguration httpConfiguration;

        private BuilderImpl(HttpConfiguration configuration, Clock clock) {
            asyncCredentialUpdateEnabled(true);
            withClock(clock);
            staleValueBehavior(StaleValueBehavior.LENIENT);
            coldStartThrottlingRetryEnabled(true);
            this.httpConfiguration = HttpConfiguration.copy(Objects.requireNonNull(configuration, "configuration"));
        }

        private String roleArn;
        private Integer durationSeconds;
        private Integer connectionTimeout;
        private Integer readTimeout;

        @Override
        public Builder developerApiEndpoint(String developerApiEndpoint) {
            this.developerApiEndpoint = developerApiEndpoint;
            return this;
        }

        @Override
        public Builder idaasInstanceId(String idaasInstanceId) {
            this.idaasInstanceId = idaasInstanceId;
            return this;
        }

        @Override
        public Builder oidcTokenProvider(OidcTokenProvider oidcTokenProvider) {
            this.oidcTokenProvider = oidcTokenProvider;
            return this;
        }

        @Override
        public Builder staleValueBehavior(StaleValueBehavior policy) {
            return super.staleValueBehavior(policy);
        }

        @Override
        public Builder durationSeconds(Integer durationSeconds) {
            this.durationSeconds = durationSeconds;
            return this;
        }

        @Override
        public Builder roleArn(String roleArn) {
            this.roleArn = roleArn;
            return this;
        }

        @Override
        public Builder connectionTimeout(Integer connectionTimeout) {
            this.connectionTimeout = connectionTimeout;
            return this;
        }

        @Override
        public Builder readTimeout(Integer readTimeout) {
            this.readTimeout = readTimeout;
            return this;
        }

        @Override
        public IDaaSPamAwsCredentialsProvider build() {
            return new IDaaSPamAwsCredentialsProvider(this);
        }
    }
}
