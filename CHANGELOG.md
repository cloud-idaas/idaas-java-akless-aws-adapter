# Changelog

## [Unreleased]

- Call `close()` on the PAM credentials provider after use. Only its SDK-managed HTTP pool is released. Injected HTTP clients remain caller-owned.

- The factory retains the Core proxy snapshot for IDaaS STS requests. Use the provider builder with an explicit `HttpConfiguration` to select a different route. Cloud service clients use their own transport settings.

### 0.1.0-beta candidate

- Preserve safe service codes and request IDs. Migrate numeric fallback checks to HTTP status and use Core 0.1.0-beta classification for retry decisions.
- Recognize `ThrottlingException` as throttling even on HTTP 400.
- Share throttling retries only without valid STS credentials. Cool down failed renewals and failed post-expiry recovery without returning expired credentials.

- Standardize User-Agent with the initiating SDK first, independent package versions, runtime and OS details, and a 512-byte header budget.
- Sanitize diagnostic labels and fall back safely for invalid overrides; keep shared Core token requests isolated from downstream components.

## [0.0.3-beta] - 2026-12-03

- Default to non-blocking STS prefetch after two thirds of the remaining lifetime. The existing synchronous refresh and hard expiration checks continue to apply.
- Send the optional STS durationSeconds query parameter when configured (900 to 43200 seconds).

## [0.0.2-beta] - 2026-11-27

- Use Core 0.0.9-beta transport settings and include the adapter artifact and version in requests to PAM and IDaaS.
- Support independent builder transport, configured factory timeouts, and normalized Developer API endpoints.

## [0.0.1-beta] - 2026-06-14

### Added
- Initial beta release of IDaaS Akless AWS Adapter SDK
- Core provider `IDaaSPamAwsCredentialsProvider` with Builder pattern for obtaining AWS STS credentials via PAM Developer API
- AWS `AwsCredentialsProvider` adapter (`IDaaSPamAwsCredentialsProviderAdapter`) compatible with all AWS SDK v2 service clients
- Static factory `IDaaSPamAklessCredentialFactory` with `createAwsCredentialsProvider` methods
- STS credential caching with stale-before-expiry automatic refresh
- Automatic protocol prefix stripping for `developerApiEndpoint`
- Builder parameter validation (developerApiEndpoint, idaasInstanceId, credentialProvider, roleExternalId)
