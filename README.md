# idaas-java-akless-aws-adapter

[![Java Version](https://img.shields.io/badge/java-8%2B-blue)](https://www.java.com/)
[![License](https://img.shields.io/badge/license-Apache%202.0-green.svg)](LICENSE)
[![Development Status](https://img.shields.io/badge/status-Beta-orange)](https://github.com/cloud-idaas/idaas-java-akless-aws-adapter)
[![Version](https://img.shields.io/badge/version-0.0.4--beta-blue)](https://github.com/cloud-idaas/idaas-java-akless-aws-adapter)

[简体中文](README_zh.md) | English

Java SDK for IDaaS (Identity as a Service) AKless AWS Adapter — Enables AK-free authentication for AWS services using IDaaS PAM (Privileged Access Management) to obtain AWS STS temporary credentials.

## HTTPS proxy

Call `close()` on the PAM credentials provider after use. Only its SDK-managed HTTP pool is released. Injected HTTP clients remain caller-owned.

The factory retains the Core proxy snapshot for IDaaS STS requests. Use the provider builder with an explicit `HttpConfiguration` to select a different route. Cloud service clients use their own transport settings.

## How It Works

```
┌──────────┐    OIDC Token    ┌──────────────┐   AWS STS Credentials   ┌─────────────┐
│  IDaaS   │ ──────────────►  │  PAM          │ ──────────────────────► │  AWS        │
│  Core    │                  │  Developer    │   (accessKeyId,         │  Service    │
│  SDK     │                  │  API          │    secretAccessKey,     │  (S3, etc.) │
└──────────┘                  └──────────────┘    sessionToken)         └─────────────┘
```

1. The IDaaS Core SDK obtains an **OIDC Token** via machine-to-machine authentication
2. This adapter sends the OIDC Token to the **PAM Developer API** to obtain AWS STS temporary credentials
3. The temporary credentials are used to authenticate with **AWS services** (S3, DynamoDB, Lambda, EC2, SQS, etc.)
4. Credentials are **automatically cached and refreshed** before expiration

## Features

- **AK-free Authentication**: Eliminates the need for long-term AWS AccessKey, uses OIDC Token to obtain AWS STS temporary credentials via IDaaS PAM, reducing the risk of credential leakage
- **AWS SDK Compatible**: Implements `AwsCredentialsProvider` interface, can be used directly with all AWS SDK v2 service clients (S3, DynamoDB, Lambda, EC2, SQS, etc.)
- **Automatic Credential Refresh**: Built-in credential caching with stale-time and prefetch-time based automatic refresh, ensuring seamless credential rotation
- **Simple Integration**: Factory class provides one-line creation of credential providers, minimizing integration effort

## Requirements

- Java >= 8
- Dependencies:
  - com.cloud-idaas:idaas-java-core-sdk >= 0.1.0-beta
  - software.amazon.awssdk:auth >= 2.25.0

## Installation

Add the following dependency to your `pom.xml`:

```xml
<dependency>
    <groupId>com.cloud-idaas</groupId>
    <artifactId>idaas-java-akless-aws-adapter</artifactId>
    <version>0.1.0-beta</version>
</dependency>
```

## Prerequisites

This SDK depends on [idaas-java-core-sdk](https://github.com/cloud-idaas/idaas-java-core-sdk). You need to complete the IDaaS Core SDK initialization before using this adapter.

1. Add and configure `idaas-java-core-sdk`, refer to [idaas-java-core-sdk README](https://github.com/cloud-idaas/idaas-java-core-sdk/blob/main/README.md) for details.

2. In the configuration file, set the `scope` to the IDaaS built-in scope for PAM:

   ```json
   {
       "scope": "urn:cloud:idaas:pam|.all"
   }
   ```

3. Complete the IDaaS Core SDK initialization:

   ```java
   import com.cloud_idaas.core.factory.IDaaSCredentialProviderFactory;

   IDaaSCredentialProviderFactory.init();
   ```

## Quick Start

The simplest way to use this SDK is through the `IDaaSPamAklessCredentialFactory` factory class:

```java
import com.cloud_idaas.core.factory.IDaaSCredentialProviderFactory;
import com.cloud_idaas.adapter.aws.pam.IDaaSPamAklessCredentialFactory;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;

// 1. Initialize IDaaS Core SDK
IDaaSCredentialProviderFactory.init();

// 2. Create an AWS credentials provider
AwsCredentialsProvider credentialsProvider =
    IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("your-role-arn");

// 3. Use with any AWS service client
S3Client s3 = S3Client.builder()
    .credentialsProvider(credentialsProvider)
    .region(Region.US_EAST_1)
    .build();
```

## Usage Examples

### Amazon S3

```java
import com.cloud_idaas.core.factory.IDaaSCredentialProviderFactory;
import com.cloud_idaas.adapter.aws.pam.IDaaSPamAklessCredentialFactory;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Bucket;

// Initialize
IDaaSCredentialProviderFactory.init();

// Create credentials provider
AwsCredentialsProvider credentialsProvider =
    IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("your-role-arn");

// Create S3 client and list buckets
S3Client s3 = S3Client.builder()
    .credentialsProvider(credentialsProvider)
    .region(Region.US_EAST_1)
    .build();

for (Bucket bucket : s3.listBuckets().buckets()) {
    System.out.println("Bucket: " + bucket.name());
}
```

### Amazon DynamoDB

```java
import com.cloud_idaas.core.factory.IDaaSCredentialProviderFactory;
import com.cloud_idaas.adapter.aws.pam.IDaaSPamAklessCredentialFactory;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

// Initialize
IDaaSCredentialProviderFactory.init();

// Create credentials provider
AwsCredentialsProvider credentialsProvider =
    IDaaSPamAklessCredentialFactory.getAwsCredentialsProvider("your-role-arn", 1800);

// Create DynamoDB client
DynamoDbClient dynamoDb = DynamoDbClient.builder()
    .credentialsProvider(credentialsProvider)
    .region(Region.US_EAST_1)
    .build();

dynamoDb.listTables().tableNames().forEach(table ->
    System.out.println("Table: " + table)
);
```

### Using Builder for Advanced Configuration

If you need to customize the endpoint, timeouts, or provide your own OIDC Token provider, use the builder pattern:

```java
import com.cloud_idaas.adapter.aws.pam.IDaaSPamAwsCredentialsProvider;
import com.cloud_idaas.core.provider.OidcTokenProvider;

OidcTokenProvider oidcTokenProvider = // ... obtain from Core SDK

IDaaSPamAwsCredentialsProvider provider = IDaaSPamAwsCredentialsProvider.builder()
    .developerApiEndpoint("https://your-pam-endpoint.example.com")
    .idaasInstanceId("your-instance-id")
    .oidcTokenProvider(oidcTokenProvider)
    .roleArn("your-role-arn")
    .connectionTimeout(3000)
    .readTimeout(8000)
    .build();

// Use directly as AwsCredentialsProvider
S3Client s3 = S3Client.builder()
    .credentialsProvider(provider)
    .region(Region.US_EAST_1)
    .build();
```

## API Reference

### IDaaSPamAklessCredentialFactory

Factory class providing a static method to create credential providers. Automatically reads configuration from the Core SDK.

| Method | Return Type | Description |
|--------|-------------|-------------|
| `getAwsCredentialsProvider(String roleArn)` | `IDaaSPamAwsCredentialsProvider` | Creates a provider using Core SDK Factory configuration |
| `getAwsCredentialsProvider(String roleArn, Integer durationSeconds)` | `IDaaSPamAwsCredentialsProvider` | Requests an STS duration of 900–43200 seconds. Use `null` for the PAM default. |

### IDaaSPamAwsCredentialsProvider

Core credentials provider that implements `AwsCredentialsProvider`. Obtains AWS STS temporary credentials from the PAM Developer API using an OIDC Token, with automatic caching and refresh.

#### Builder Parameters

| Parameter | Type | Required | Default | Description |
|-----------|------|----------|---------|-------------|
| developerApiEndpoint | String | Yes | - | PAM Developer API endpoint |
| idaasInstanceId | String | Yes | - | IDaaS instance ID |
| oidcTokenProvider | OidcTokenProvider | Yes | - | OIDC Token provider from Core SDK |
| roleArn | String | Yes | - | Cloud Account Role ARN |
| connectionTimeout | Integer | No | 5000 | Connection timeout in milliseconds |
| readTimeout | Integer | No | 10000 | Read timeout in milliseconds |
| durationSeconds | Integer | No | PAM default | Requested STS duration in seconds (900–43200). Set this on the builder. |
| asyncCredentialUpdateEnabled | boolean | No | true | Set to false to prefetch on the calling thread. |

The role-only factory uses the PAM default duration. Reuse the provider across requests to benefit from its cache.

The no-argument builder uses Core HttpConfiguration defaults. For the adapter-owned transport, explicit builder timeouts override HttpConfiguration settings. When injecting an HTTP client, set the socket timeouts on that client. Combining an injected client with a builder timeout override fails during build(). Use HTTPS for PAM requests to protect credentials in transit. Explicit HTTP endpoints retain support for local integration and emit a warning. Supply an HTTP(S) base URL or bare host without embedded credentials, a query, or a fragment. Existing standalone builders that need factory-configured TLS or transport settings can pass them to builder(HttpConfiguration).

#### Key Methods

| Method | Return Type | Description |
|--------|-------------|-------------|
| `resolveCredentials()` | `AwsCredentials` | Returns cached `AwsSessionCredentials` (includes `accessKeyId`, `secretAccessKey`, `sessionToken`, `expirationTime`), auto-refreshes if expired |

## Environment Variables

| Variable | Description |
|----------|-------------|
| `CLOUD_IDAAS_CONFIG_PATH` | Path to the IDaaS configuration file. Defaults to `cloud_idaas.json` in the classpath |
| `IDAAS_CLIENT_SECRET` | Client secret for IDaaS authentication. Recommended over storing secrets in the config file |

## Upgrading to 0.1.0-beta

A safe service code such as `service_unavailable` can replace the numeric fallback `503`. Use the HTTP status for status checks. HTTP 4xx remains `ClientException` and 5xx remains `ServerException`. Pass the caught exception to `com.cloud_idaas.core.exception.ErrorClassifier.classify(error)` and use `getKind()`, `isThrottling()` and `isRetryable()` to decide how to handle it. Record `getRequestId()` when available. Avoid logging response bodies or credentials.

Ordinary renewal failures keep valid credentials. Before the stale threshold, failed prefetch allows continued use. At that threshold only `LENIENT` can fall back after a failed refresh. `STRICT` reports failure. Both modes observe cooldowns of 1, 2, 4, 8 and then 10 seconds with up to 20% added jitter. A valid `Retry-After` can extend the wait up to 60 seconds.

Cold starts have no local cooldown. Expiration clears the previous local cooldown once and preserves server limits. The first eligible call starts one shared refresh. Failure starts a new cooldown at one second. Expired credentials are never returned.

Only throttling without valid STS credentials triggers up to three short retries by the shared refresh. The 2-second budget limits scheduled backoffs. A late wake-up counts against future waits. The scheduled retry still runs if the 3500 ms budget and caller deadline allow it. The 3,500 ms budget includes network time and sleep and limits when another retry may start. An in-flight request can still succeed later. A waiter can time out independently.

Treat `ThrottlingException` as throttling even on HTTP 400.

## Support and Feedback

- **Email**: cloudidaas@list.alibaba-inc.com
- **Issues**: [Submit an Issue](https://github.com/cloud-idaas/idaas-java-akless-aws-adapter/issues)

## License

This project is licensed under the [Apache License 2.0](LICENSE).
