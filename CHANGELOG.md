# Changelog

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
