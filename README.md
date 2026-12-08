# InterChatServer

This project was created using the [Ktor Project Generator](https://start.ktor.io).

Here are some useful links to get you started:

* [Ktor Documentation](https://ktor.io/docs/home.html)
* [Ktor GitHub page](https://github.com/ktorio/ktor)
* [Ktor Slack chat](https://app.slack.com/client/T09229ZC6/C0A974TJ9). [Request an invite](https://surveys.jetbrains.com/s3/kotlin-slack-sign-up).

## Features

Here's a list of features included in this project:

| Name                                                                                  | Description                                                                        |
|---------------------------------------------------------------------------------------|------------------------------------------------------------------------------------|
| [WebSockets](https://start.ktor.io/p/io.ktor/server-websockets)                       | Adds WebSocket protocol support for bidirectional client connections               |
| [Resources](https://start.ktor.io/p/io.ktor/server-resources)                         | Provides type-safe routing                                                         |
| [Authentication](https://start.ktor.io/p/io.ktor/server-auth)                         | Provides extension point for handling the Authorization header                     |
| [Authentication OAuth](https://start.ktor.io/p/io.ktor/server-auth-oauth)             | Handles OAuth Bearer authentication scheme                                         |
| [Authentication Basic](https://start.ktor.io/p/io.ktor/server-auth-basic)             | Handles 'Basic' username / password authentication scheme                          |
| [Content Negotiation](https://start.ktor.io/p/io.ktor/server-content-negotiation)     | Provides automatic content conversion according to Content-Type and Accept headers |
| [kotlinx.serialization](https://start.ktor.io/p/io.ktor/server-kotlinx-serialization) | Handles JSON serialization using kotlinx.serialization library                     |
| [Exposed](https://start.ktor.io/p/org.jetbrains/server-exposed)                       | Adds Exposed database to your application                                          |

## Building & Running

To build or run the project, use one of the following tasks:

| Task              | Description       |
|-------------------|-------------------|
| `./gradlew test`  | Run the tests     |
| `./gradlew build` | Build the project |
| `./gradlew run`   | Run the server    |

If the server starts successfully, you'll see the following output:

```
2024-12-04 14:32:45.584 [main] INFO  Application - Application started in 0.303 seconds.
2024-12-04 14:32:45.682 [main] INFO  Application - Responding at http://0.0.0.0:8080
```

## API v1 deployment

Expose this service on its dedicated hostname over HTTPS and WSS. Terminate TLS
at the ingress and keep the Ktor listener private. It binds to `127.0.0.1`
by default. Set `HOST` to the required bind address when using an ingress
on a separate host or in a container network, and restrict access to that listener.
Request rate limits in Ktor use the peer address. If ingress aggregates clients
behind one address, the API limit applies to their combined traffic. Apply
per-client limits at the ingress as well.

- Auth endpoints are under `/v1/auth`. Velocity sends internal approval requests
  to `https://interchat-api.azisaba.net/v1/auth/internal/verification-requests/{request_id}/approve`.
- Existing HTTP endpoints are under `/v1`. Protected routes accept the access
  token in the Authorization header. Both `/v1/stream` and
  `/v1/stream/web` accept `{"type":"auth","access_token":"<token>"}`
  as a text frame after connecting.
- Keep Authorization headers and auth request/response bodies out of ingress
  and application logs. All app instances must share the same auth database.
  Each instance checks active WebSocket sessions against it once per second.


### Cloudflare mTLS for Velocity

The Minecraft login target for the Mod is `interchat-verify.azisaba.net`.
Velocity calls the approval endpoint on `interchat-api.azisaba.net`.

1. Route `interchat-api.azisaba.net` through Cloudflare Tunnel to Ktor, preserving
   the public Host header. With a cloudflared sidecar in the Ktor Pod, use
   `http://127.0.0.1:8080` and leave `VERIFY_TRUSTED_PROXY_ADDRESSES` at its
   default of `127.0.0.1`. For a separate cloudflared Deployment, expose Ktor
   through a private ClusterIP Service, set `HOST=0.0.0.0` for IPv4, and use
   an ingress NetworkPolicy that permits the API port only from the
   cloudflared Pods selected by namespace and Pod labels. The CNI must enforce
   NetworkPolicy. Set `VERIFY_TRUSTED_PROXY_ADDRESSES` to the immediate socket
   peer IPs or their CIDRs, separated by commas, for example
   `10.244.8.0/24,fd00:10:244:8::/64`. Use your actual source ranges.
   A Pod CIDR can include unrelated workloads, so keep the NetworkPolicy in
   place even when the address check matches the entire Pod subnet. The server
   matches the socket peer address and ignores forwarded IP headers.
2. Issue a Cloudflare client certificate for verify Velocity and enable mTLS
   for the API hostname. Install the client certificate and its private key
   on Velocity. Configure a WAF custom rule with action **Block** and this filter.

```text
http.host eq "interchat-api.azisaba.net"
and starts_with(http.request.uri.path, "/v1/auth/internal/")
and (not cf.tls_client_auth.cert_verified or cf.tls_client_auth.cert_revoked)
```

3. Add these **Request Header Transform Rules** in order in the Cloudflare zone.
   Apply the removal rule to every hostname that can reach Ktor.

| Operation | Filter | Header | Value |
| --- | --- | --- | --- |
| Remove | `true` | `Client-Cert` | |
| Set dynamic | `http.host eq "interchat-api.azisaba.net" and starts_with(http.request.uri.path, "/v1/auth/internal/") and cf.tls_client_auth.cert_verified and not cf.tls_client_auth.cert_revoked and not cf.tls_client_auth.cert_rfc9440_too_large` | `Client-Cert` | `cf.tls_client_auth.cert_rfc9440` |

4. Set `VERIFY_CLIENT_CERT_SHA256` to the SHA-256 fingerprint of the issued
   leaf certificate on InterChatServer. Calculate it with
   `openssl x509 -in verify-client.pem -noout -fingerprint -sha256`
   and copy the value following the equals sign. During rotation, put both
   fingerprints in the setting separated by a comma, switch Velocity to the
   new certificate, and remove the old fingerprint after the switch.

The approval endpoint checks the API hostname, the immediate socket peer,
and the forwarded leaf certificate fingerprint. It rejects requests when the
fingerprint allowlist is empty. Route every request that can reach the trusted
listener through the header removal rule. Keep the connector and listener on
a private path reserved for trusted components.

[Cloudflare mTLS setup](https://developers.cloudflare.com/ssl/client-certificates/enable-mtls/) ·
[Certificate forwarding](https://developers.cloudflare.com/ssl/client-certificates/forward-a-client-certificate/)

The MariaDB integration test uses `INTERCHAT_TEST_DATABASE_URL` and
`INTERCHAT_TEST_GUILD_DATABASE_URL` for two dedicated test databases.
It creates the schema and writes test data. Set `INTERCHAT_TEST_DATABASE_USER`
and `INTERCHAT_TEST_DATABASE_PASSWORD` for the test database account.
