# Client foundations

The repository now contains three bounded client shells that use the gateway contract:

- `clients/web-dashboard` is an Angular standalone application with the shared Home/Plan/Calendar/
  Money/Vault/Assistant/Sessions/Settings information architecture, responsive navigation, visible
  focus, reduced-motion and dark-mode behavior, bounded Analytics reads, and explicit loading,
  partial, empty, unavailable, and retry states. It does not store bearer credentials.
- `clients/desktop-client` is a JavaFX application module with the same destination terminology,
  keyboard-selectable native rail, accessible status text, password registration and sign-in,
  OS-backed session restoration, and bounded authenticated requests over HTTPS. See
  [desktop setup](../CONTRIBUTING.md#requirements) and [ADR-052](adr/ADR-052-desktop-session-coordination.md).
- `clients/mobile` is a Flutter shell with shared Home/Plan/Calendar/Money/Vault/Assistant/
  Sessions/Settings navigation, a platform-secure password authentication boundary, native bottom
  navigation, dynamic text-friendly cards, bounded bearer-authenticated HTTP reads, refresh/retry
  states, and widget coverage. Flutter SDK/CI is an external prerequisite on hosts where it is not installed.
  The gateway origin is supplied with `--dart-define=LIFEOS_API_BASE_URL=...` (use the host-loopback
  address appropriate to the target emulator/device); the keystore is cleared on sign-out.

Run `./gradlew :clients:desktop-client:test` for the desktop JVM checks. Offline caching, push
notifications, desktop and mobile passkey UI, and the full task, calendar, and media workflows
remain follow-up work.

## Local HTTPS gateway

Follow the PostgreSQL credential-file steps in
[Getting started](../CONTRIBUTING.md#getting-started) to set
`LIFEOS_POSTGRES_CREDENTIAL_FILE` and the matching `LIFEOS_POSTGRES_PASSWORD`
before starting Compose. From the repository root, start the backing services
and create independent development secrets in a private, ignored file:

```bash
docker compose --env-file infrastructure/docker-compose/.env \
    -f infrastructure/docker-compose/docker-compose.yml up -d --wait postgres redis
desktop_tls="$PWD/.gradle/desktop-tls"
mkdir -p "$desktop_tls"
chmod 700 "$desktop_tls"
if [ ! -e "$desktop_tls/auth.env" ]; then
    (umask 077
     for setting in IDENTITY_GATEWAY_WORKLOAD_TOKEN IDENTITY_JWT_SIGNING_SECRET \
         IDENTITY_REGISTRATION_IDEMPOTENCY_SECRET IDENTITY_RATE_LIMIT_KEY_SECRET \
         IDENTITY_AUDIT_CLIENT_FINGERPRINT_SECRET IDENTITY_REFRESH_REPLAY_ENCRYPTION_SECRET \
         IDENTITY_PASSKEY_RECOVERY_SECRET LIFEOS_GATEWAY_RATE_LIMIT_KEY_SECRET; do
         secret=$(openssl rand -hex 32) || exit 1
         printf '%s=%s\n' "$setting" "$secret"
     done > "$desktop_tls/auth.env")
fi
```

Start Identity and the gateway from the repository root in separate terminals.
In **both** service terminals, export the same settings so the gateway and
Identity share the local gateway workload token:

```bash
set -a
source infrastructure/docker-compose/.env
source .gradle/desktop-tls/auth.env
set +a
export SPRING_DATA_REDIS_HOST=127.0.0.1
```

In the Identity terminal:

```bash
IDENTITY_RECOVERY_NOTIFICATION_RELAY_ENABLED=false \
    ./gradlew :services:identity-service:bootRun --args='--server.address=127.0.0.1'
```

In the gateway terminal:

```bash
LIFEOS_GATEWAY_IDENTITY_UPSTREAM=http://127.0.0.1:8081 \
    LIFEOS_GATEWAY_IDENTITY_BASE_URL=http://127.0.0.1:8081 \
    ./gradlew :services:gateway-service:bootRun --args='--server.address=127.0.0.1'
```

Before starting Caddy, check that both readiness endpoints return HTTP 200
with status `UP`:

```bash
curl --fail --silent --show-error http://127.0.0.1:9081/actuator/health/readiness
curl --fail --silent --show-error http://127.0.0.1:9080/actuator/health/readiness
```

In another terminal, use [Caddy](https://caddyserver.com/docs/quick-starts/reverse-proxy)
to provide HTTPS at a loopback address:

```bash
desktop_tls="$PWD/.gradle/desktop-tls"
mkdir -p "$desktop_tls"
chmod 700 "$desktop_tls"
cat > "$desktop_tls/Caddyfile" <<'EOF'
{
    admin off
    auto_https disable_redirects
    skip_install_trust
}
https://127.0.0.1:8443 {
    bind 127.0.0.1
    tls internal
    reverse_proxy 127.0.0.1:8080
}
EOF
XDG_DATA_HOME="$desktop_tls/data" XDG_CONFIG_HOME="$desktop_tls/config" \
    caddy run --config "$desktop_tls/Caddyfile" --adapter caddyfile
```

After Caddy starts, copy the Java 25 trust store and import the local CA into
the copy. These commands assume `JAVA_HOME` points to a JDK with the standard
`cacerts` password. From the repository root in a second terminal:

```bash
desktop_tls="$PWD/.gradle/desktop-tls"
cp "$JAVA_HOME/lib/security/cacerts" "$desktop_tls/cacerts"
"$JAVA_HOME/bin/keytool" -importcert -noprompt -alias lifeos-local -storepass changeit \
    -keystore "$desktop_tls/cacerts" -file "$desktop_tls/data/caddy/pki/authorities/local/root.crt"
JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=\"$desktop_tls/cacerts\" -Djavax.net.ssl.trustStorePassword=changeit" \
    LIFEOS_API_BASE_URL=https://127.0.0.1:8443 ./gradlew :clients:desktop-client:run
```

Use the same hostname or IP address in the origin and gateway certificate.
Close the desktop window and stop the local services in their terminals when
finished. Identity and the gateway are sufficient for sign-in and session
recovery. The destination views need their corresponding backend services.

## Remote logout recovery

If desktop sign-out reports that remote revocation could not be confirmed,
contact your LifeOS administrator or support contact. Share the approximate
sign-in and sign-out times to help identify the session.
Keep your password and tokens in your own trusted client.

Support can guide you through the following steps using the documented
[Identity session API](api/identity-service.md). Sign in to the same LifeOS
account through a trusted HTTPS API client and use your own access token:

1. Call `GET /api/v1/auth/sessions`. If the response has a `nextCursor`, use
   it as the URL-encoded `?cursor=` value on the next request. Desktop entries
   can appear as “Unknown device” with no OS information. Exclude the entry
   marked `current`. Compare `createdAt` with the desktop sign-in time and
   use `lastUsedAt` as an additional timing clue. If more than one entry
   fits, leave them alone unless you want to sign out every other device
   with `POST /api/v1/auth/sessions/revoke-others`.
2. For a confirmed match, call `POST /api/v1/auth/sessions/{sessionId}/revoke`
   with that session ID. The API only revokes sessions for the account that
   authenticated. A support agent's own token cannot revoke your session.
3. List the sessions again and confirm the same `sessionId` reports
   `revoked: true` or is absent after checking all pages. After bulk revocation, confirm that
   the current session is the only active entry. A standalone HTTP 204 response
   gives no confirmation about a particular session.
