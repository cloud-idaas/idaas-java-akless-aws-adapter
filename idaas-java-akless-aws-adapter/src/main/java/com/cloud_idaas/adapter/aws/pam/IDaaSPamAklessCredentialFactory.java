package com.cloud_idaas.adapter.aws.pam;

import com.cloud_idaas.core.config.UserAgentContext;
import com.cloud_idaas.core.factory.IDaaSCredentialProviderFactory;

/**
 * Factory for creating AWS credentials providers with IDaaS PAM AKless authentication.
 *
 * <p>Provides a convenient static method that creates an {@link IDaaSPamAwsCredentialsProvider}
 * backed by IDaaS PAM, enabling AK-free (AccessKey-less) access to AWS services.
 */
public class IDaaSPamAklessCredentialFactory {

    private IDaaSPamAklessCredentialFactory() {
    }

    /**
     * Creates an AWS credentials provider using configuration from the Core SDK Factory.
     *
     * <p>The Developer API endpoint, IDaaS instance ID, and OIDC Token provider are
     * automatically obtained from {@link IDaaSCredentialProviderFactory}.
     *
     * @param roleArn Cloud Account Role ARN
     * @return an {@link IDaaSPamAwsCredentialsProvider} backed by IDaaS PAM
     */
    public static IDaaSPamAwsCredentialsProvider getAwsCredentialsProvider(String roleArn) {
        return getAwsCredentialsProvider(roleArn, null);
    }

    /**
     * Creates an AWS credentials provider using Core SDK configuration and an optional STS duration.
     *
     * @param roleArn Cloud Account Role ARN
     * @param durationSeconds requested STS duration from 900 to 43200 seconds, or null for the PAM default
     * @return an {@link IDaaSPamAwsCredentialsProvider} backed by IDaaS PAM
     * @throws IllegalArgumentException if the requested duration is outside the supported range
     */
    public static IDaaSPamAwsCredentialsProvider getAwsCredentialsProvider(String roleArn, Integer durationSeconds) {
        return UserAgentContext.withComponents(IDaaSPamAwsCredentialsProvider.COMPONENTS, () -> {
            // A null scope selects the configured default permission set.
            IDaaSCredentialProviderFactory.RequestContext context =
                    IDaaSCredentialProviderFactory.captureRequestContextWithProvider(null);
            return IDaaSPamAwsCredentialsProvider.builder(context.getHttpConfiguration())
                    .staleValueBehavior(context.getStaleValueBehavior())
                    .oidcTokenProvider(context.getCredentialProvider())
                    .developerApiEndpoint(context.getDeveloperApiEndpoint())
                    .idaasInstanceId(context.getIdaasInstanceId())
                    .roleArn(roleArn)
                    .durationSeconds(durationSeconds)
                    .build();
        });
    }
}
